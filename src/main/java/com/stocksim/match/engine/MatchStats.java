package com.stocksim.match.engine;

import com.stocksim.common.properties.MatchProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.Map;
import java.util.Collection;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class MatchStats {

    private static final int BUY = 1;
    private static final int SELL = 2;
    private static final int BOTH = BUY | SELL;
    private static final Set<String> TIMED_METRICS = Set.of(
            "match.accept.latency",
            "match.accept.pure.latency",
            "match.accept.validate.latency",
            "match.accept.account.latency",
            "match.accept.dispatch.latency",
            "match.loop.latency",
            "deal.fact.commit.latency",
            "booking.lag",
            "booking.delivery.latency",
            "booking.queue.lag",
            "booking.processing.latency",
            "booking.retry.backoff");

    private static final long PENDING_TTL_NANOS = TimeUnit.MINUTES.toNanos(10);

    private final MeterRegistry registry;
    private final String mode;
    private final ConcurrentHashMap<String, CommitStamp> pendingBookings = new ConcurrentHashMap<>();
    private final AtomicLong pendingRegistrations = new AtomicLong();
    private final ThreadLocal<Map<Integer, BookingAttempt>> currentAttempts =
            ThreadLocal.withInitial(HashMap::new);
    private final AtomicInteger lastJournalBatchSize = new AtomicInteger();

    public MatchStats(MeterRegistry registry, MatchProperties properties) {
        this.registry = registry;
        this.mode = properties.getEngine();
        registry.config().meterFilter(new MeterFilter() {
            @Override
            public DistributionStatisticConfig configure(Meter.Id id, DistributionStatisticConfig config) {
                if (!TIMED_METRICS.contains(id.getName())) {
                    return config;
                }
                return DistributionStatisticConfig.builder()
                        .percentiles(0.50, 0.95, 0.99)
                        .serviceLevelObjectives(switch (id.getName()) {
                            case "booking.lag" -> 5_000_000_000D;
                            case "deal.fact.commit.latency" -> 100_000_000D;
                            default -> 50_000_000D;
                        })
                        .build().merge(config);
            }
        });
        timer("match.accept.latency", "下单受理耗时");
        timer("match.accept.pure.latency", "纯受理耗时（校验+冻结事务，不含提交后派发）");
        timer("match.accept.validate.latency", "受理校验耗时");
        timer("match.accept.account.latency", "受理账户锁+冻结事务耗时");
        timer("match.accept.dispatch.latency", "提交后派发撮合耗时");
        timer("match.loop.latency", "撮合循环耗时");
        timer("deal.fact.commit.latency", "成交事实本地事务提交耗时");
        timer("booking.lag", "事实提交到单侧记账完成延迟", "side", "buy");
        timer("booking.lag", "事实提交到单侧记账完成延迟", "side", "sell");
        timer("booking.delivery.latency", "消息投递提交耗时", "side", "buy");
        timer("booking.delivery.latency", "消息投递提交耗时", "side", "sell");
        timer("booking.queue.lag", "消息发送到首次消费的排队延迟", "side", "buy");
        timer("booking.queue.lag", "消息发送到首次消费的排队延迟", "side", "sell");
        timer("booking.processing.latency", "单侧记账处理耗时", "side", "buy");
        timer("booking.processing.latency", "单侧记账处理耗时", "side", "sell");
        timer("booking.retry.backoff", "重试挂起与补偿等待耗时", "side", "buy");
        timer("booking.retry.backoff", "重试挂起与补偿等待耗时", "side", "sell");
        Gauge.builder("match.pending.bookings", pendingBookings, Map::size)
                .description("等待双侧记账完成的成交数")
                .register(registry);
        Gauge.builder("match.journal.batch.size", lastJournalBatchSize, AtomicInteger::get)
                .description("最近一个成交批次的事实笔数")
                .register(registry);
    }

    public MeterRegistry registry() {
        return registry;
    }

    public Timer.Sample startAccept() {
        return Timer.start(registry);
    }

    public void recordAccept(Timer.Sample sample, boolean success) {
        sample.stop(timer("match.accept.latency", "下单受理耗时", "outcome", success ? "success" : "error"));
    }

    public Timer.Sample startAcceptPure() {
        return Timer.start(registry);
    }

    public void recordAcceptPure(Timer.Sample sample, boolean success) {
        recordSegment("match.accept.pure.latency", "纯受理耗时（校验+冻结事务，不含提交后派发）",
                sample, success);
    }

    public Timer.Sample startAcceptValidate() {
        return Timer.start(registry);
    }

    public void recordAcceptValidate(Timer.Sample sample, boolean success) {
        recordSegment("match.accept.validate.latency", "受理校验耗时", sample, success);
    }

    public Timer.Sample startAcceptAccount() {
        return Timer.start(registry);
    }

    public void recordAcceptAccount(Timer.Sample sample, boolean success) {
        recordSegment("match.accept.account.latency", "受理账户锁+冻结事务耗时", sample, success);
    }

    public Timer.Sample startAcceptDispatch() {
        return Timer.start(registry);
    }

    public void recordAcceptDispatch(Timer.Sample sample, boolean success) {
        recordSegment("match.accept.dispatch.latency", "提交后派发撮合耗时", sample, success);
    }

    public Timer.Sample startLoop() {
        return Timer.start(registry);
    }

    public void recordLoop(Timer.Sample sample) {
        sample.stop(timer("match.loop.latency", "撮合循环耗时"));
    }

    public Timer.Sample startFactCommit() {
        return Timer.start(registry);
    }

    public void recordFactCommit(String dealNo, Timer.Sample sample, String outcome) {
        lastJournalBatchSize.set(1);
        if ("success".equals(outcome)) {
            registerPendingFact(dealNo);
        }
        sample.stop(timer("deal.fact.commit.latency", "成交事实本地事务提交耗时", "outcome", outcome));
    }

    public void recordFactCommitBatch(Collection<String> dealNos, Timer.Sample sample, String outcome) {
        lastJournalBatchSize.set(dealNos.size());
        if ("success".equals(outcome) || "duplicate".equals(outcome)) {
            for (String dealNo : dealNos) {
                registerPendingFact(dealNo);
            }
        }
        sample.stop(timer("deal.fact.commit.latency", "成交事实本地事务提交耗时", "outcome", outcome));
    }

    private void registerPendingFact(String dealNo) {
        // 单侧转人工/失败的成交不会走到双侧完成移除，定期淘汰超时条目避免 Gauge 无界增长
        if ((pendingRegistrations.incrementAndGet() & 0xFFF) == 0) {
            long cutoff = System.nanoTime() - PENDING_TTL_NANOS;
            pendingBookings.entrySet().removeIf(entry -> entry.getValue().committedAt < cutoff);
        }
        pendingBookings.putIfAbsent(dealNo, new CommitStamp(dealNo));
    }

    public void recordBookingSendStarted(String dealNo, int side, long startedAtNanos) {
        CommitStamp stamp = pendingBookings.get(dealNo);
        if (stamp != null) {
            stamp.side(side).sendStartedAt.compareAndSet(0, startedAtNanos);
        }
    }

    public void recordBookingSendFinished(String dealNo, int side, long startedAtNanos) {
        CommitStamp stamp = pendingBookings.get(dealNo);
        if (stamp == null) {
            return;
        }
        long elapsed = Math.max(0, System.nanoTime() - startedAtNanos);
        SideStamp sideStamp = stamp.side(side);
        if (sideStamp.sendStartedAt.get() == startedAtNanos) {
            sideStamp.deliveryNanos.compareAndSet(0, elapsed);
        }
        timer("booking.delivery.latency", "消息投递提交耗时", "side", sideName(side))
                .record(elapsed, TimeUnit.NANOSECONDS);
    }

    public void beginBookingAttempt(String dealNo, int side) {
        CommitStamp stamp = pendingBookings.get(dealNo);
        if (stamp == null) {
            return;
        }
        SideStamp sideStamp = stamp.side(side);
        long now = System.nanoTime();
        if (sideStamp.firstReceivedAt.compareAndSet(0, now)) {
            long sentAt = sideStamp.sendStartedAt.get();
            if (sentAt > 0) {
                sideStamp.queueNanos.set(Math.max(0, now - sentAt));
            }
        }
        // N2 合并消费同线程记双侧：按侧保存尝试，提交/回滚后按侧归集阶段耗时
        currentAttempts.get().put(side, new BookingAttempt(stamp, sideStamp, side, now));
    }

    public void finishBookingAttempt() {
        Map<Integer, BookingAttempt> attempts = currentAttempts.get();
        currentAttempts.remove();
        for (BookingAttempt attempt : attempts.values()) {
            if (!attempt.accounted) {
                attempt.sideStamp.processingNanos.addAndGet(Math.max(0, System.nanoTime() - attempt.startedAt));
            }
        }
    }

    public void recordBookingCommitted(String dealNo, int side) {
        CommitStamp stamp = pendingBookings.get(dealNo);
        if (stamp == null) {
            return;
        }
        int bit = side == BUY ? BUY : SELL;
        int completed;
        do {
            completed = stamp.completedSides.get();
            if ((completed & bit) != 0) {
                return;
            }
        } while (!stamp.completedSides.compareAndSet(completed, completed | bit));
        long now = System.nanoTime();
        long totalLag = now - stamp.committedAt;
        timer("booking.lag", "事实提交到单侧记账完成延迟",
                "side", side == BUY ? "buy" : "sell")
                .record(totalLag, TimeUnit.NANOSECONDS);
        recordAttemptStages(dealNo, side, now, totalLag);
        if ((completed | bit) == BOTH) {
            pendingBookings.remove(dealNo, stamp);
        }
    }

    private void recordAttemptStages(String dealNo, int side, long now, long totalLag) {
        BookingAttempt attempt = currentAttempts.get().get(side);
        if (attempt == null || !dealNo.equals(attempt.stamp.dealNo) || attempt.side != side) {
            return;
        }
        attempt.accounted = true;
        SideStamp sideStamp = attempt.sideStamp;
        long processing = sideStamp.processingNanos.addAndGet(Math.max(0, now - attempt.startedAt));
        String sideName = sideName(side);
        timer("booking.processing.latency", "单侧记账处理耗时", "side", sideName)
                .record(processing, TimeUnit.NANOSECONDS);
        long sentAt = sideStamp.sendStartedAt.get();
        if (sentAt == 0) {
            return;
        }
        long delivery = sideStamp.deliveryNanos.get();
        long queue = Math.max(0, sideStamp.queueNanos.get() - delivery);
        long backoff = Math.max(0, totalLag - processing - delivery - queue);
        timer("booking.queue.lag", "消息发送到首次消费的排队延迟", "side", sideName)
                .record(queue, TimeUnit.NANOSECONDS);
        timer("booking.retry.backoff", "重试挂起与补偿等待耗时", "side", sideName)
                .record(backoff, TimeUnit.NANOSECONDS);
    }

    private static String sideName(int side) {
        return side == BUY ? "buy" : "sell";
    }

    private void recordSegment(String name, String description, Timer.Sample sample, boolean success) {
        sample.stop(timer(name, description, "outcome", success ? "success" : "error"));
    }

    private Timer timer(String name, String description, String... tags) {
        return Timer.builder(name).description(description).publishPercentileHistogram()
                .publishPercentiles(0.50, 0.95, 0.99)
                .tags("mode", mode).tags(tags).register(registry);
    }

    private static final class CommitStamp {
        private final String dealNo;
        private final long committedAt;
        private final AtomicInteger completedSides = new AtomicInteger();
        private final SideStamp buy = new SideStamp();
        private final SideStamp sell = new SideStamp();

        private CommitStamp(String dealNo) {
            this.dealNo = dealNo;
            this.committedAt = System.nanoTime();
        }

        private SideStamp side(int side) {
            return side == BUY ? buy : sell;
        }
    }

    private static final class SideStamp {
        private final AtomicLong sendStartedAt = new AtomicLong();
        private final AtomicLong deliveryNanos = new AtomicLong();
        private final AtomicLong firstReceivedAt = new AtomicLong();
        private final AtomicLong queueNanos = new AtomicLong();
        private final AtomicLong processingNanos = new AtomicLong();
    }

    private static final class BookingAttempt {
        private final CommitStamp stamp;
        private final SideStamp sideStamp;
        private final int side;
        private final long startedAt;
        private boolean accounted;

        private BookingAttempt(CommitStamp stamp, SideStamp sideStamp, int side, long startedAt) {
            this.stamp = stamp;
            this.sideStamp = sideStamp;
            this.side = side;
            this.startedAt = startedAt;
        }
    }
}
