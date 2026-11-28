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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
            "booking.lag");

    private final MeterRegistry registry;
    private final String mode;
    private final ConcurrentHashMap<String, CommitStamp> pendingBookings = new ConcurrentHashMap<>();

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
        timer("booking.lag", "事实提交到单侧记账完成延迟");
        timer("booking.lag", "事实提交到单侧记账完成延迟", "side", "buy");
        timer("booking.lag", "事实提交到单侧记账完成延迟", "side", "sell");
        Gauge.builder("match.pending.bookings", pendingBookings, Map::size)
                .description("等待双侧记账完成的成交数")
                .register(registry);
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
        if ("success".equals(outcome)) {
            pendingBookings.putIfAbsent(dealNo, new CommitStamp(System.nanoTime()));
        }
        sample.stop(timer("deal.fact.commit.latency", "成交事实本地事务提交耗时", "outcome", outcome));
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
        timer("booking.lag", "事实提交到单侧记账完成延迟",
                "side", side == BUY ? "buy" : "sell")
                .record(System.nanoTime() - stamp.committedAt, TimeUnit.NANOSECONDS);
        if ((completed | bit) == BOTH) {
            pendingBookings.remove(dealNo, stamp);
        }
    }

    private void recordSegment(String name, String description, Timer.Sample sample, boolean success) {
        sample.stop(timer(name, description, "outcome", success ? "success" : "error"));
    }

    private Timer timer(String name, String description, String... tags) {
        return Timer.builder(name).description(description).publishPercentileHistogram()
                .tags("mode", mode).tags(tags).register(registry);
    }

    private static final class CommitStamp {
        private final long committedAt;
        private final AtomicInteger completedSides = new AtomicInteger();

        private CommitStamp(long committedAt) {
            this.committedAt = committedAt;
        }
    }
}
