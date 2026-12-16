package com.stocksim.match.engine;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.stocksim.common.Amounts;
import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.TradeCalendar;
import com.stocksim.common.alarm.AlertNotifier;
import com.stocksim.common.properties.MatchProperties;
import com.stocksim.common.properties.PerfProperties;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.match.entity.DealRecord;
import com.stocksim.match.mapper.DealBookingTaskMapper;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.match.notify.JournalDealNotifier;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.stock.event.QuoteChangedEvent;
import com.stocksim.stock.mapper.StockQuoteMapper;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.stream.Collectors;

@Component
public class DealJournal {

    private static final Logger log = LoggerFactory.getLogger(DealJournal.class);
    private static final long ACK_TIMEOUT_MS = 1_000;

    private final MatchProperties properties;
    private final PerfProperties perfProperties;
    private final DealRecordMapper dealRecordMapper;
    private final DealBookingTaskMapper bookingTaskMapper;
    private final TradeOrderMapper tradeOrderMapper;
    private final StockQuoteMapper stockQuoteMapper;
    private final TransactionTemplate transactionTemplate;
    private final MatchStats stats;
    private final JournalDealNotifier notifier;
    private final AlertNotifier alertNotifier;
    private final ApplicationEventPublisher eventPublisher;
    private final MatchTestHooks testHooks;
    private final BlockingQueue<DealDraft> queue;
    private final AtomicInteger pendingDrafts = new AtomicInteger();
    private final Object stateLock = new Object();

    private volatile boolean accepting;
    private volatile boolean halted;
    private Thread thread;
    private volatile AckSink ackSink = command -> false;
    private volatile Consumer<String> haltHandler = reason -> { };

    public DealJournal(MatchProperties properties, PerfProperties perfProperties,
                       DealRecordMapper dealRecordMapper,
                       DealBookingTaskMapper bookingTaskMapper, TradeOrderMapper tradeOrderMapper,
                       StockQuoteMapper stockQuoteMapper, TransactionTemplate transactionTemplate,
                       MatchStats stats, JournalDealNotifier notifier, AlertNotifier alertNotifier,
                       ApplicationEventPublisher eventPublisher,
                       ObjectProvider<MatchTestHooks> testHooks) {
        this.properties = properties;
        this.perfProperties = perfProperties;
        this.dealRecordMapper = dealRecordMapper;
        this.bookingTaskMapper = bookingTaskMapper;
        this.tradeOrderMapper = tradeOrderMapper;
        this.stockQuoteMapper = stockQuoteMapper;
        this.transactionTemplate = transactionTemplate;
        this.stats = stats;
        this.notifier = notifier;
        this.alertNotifier = alertNotifier;
        this.eventPublisher = eventPublisher;
        this.testHooks = testHooks.getIfAvailable();
        this.queue = new ArrayBlockingQueue<>(properties.getJournal().getQueueCapacity());
    }

    public void setAckSink(AckSink ackSink) {
        this.ackSink = ackSink;
    }

    public void setHaltHandler(Consumer<String> haltHandler) {
        this.haltHandler = haltHandler;
    }

    public boolean offer(DealDraft draft) {
        synchronized (stateLock) {
            if (!accepting || halted) {
                return false;
            }
            pendingDrafts.incrementAndGet();
            if (queue.offer(draft)) {
                return true;
            }
            pendingDrafts.decrementAndGet();
            return false;
        }
    }

    public boolean start() {
        synchronized (stateLock) {
            if (halted || (thread != null && thread.isAlive())) {
                return false;
            }
            accepting = true;
            thread = new Thread(this::run, "deal-journal");
            thread.setDaemon(true);
            thread.start();
            return true;
        }
    }

    public void resumeFromHalt() {
        Thread current;
        synchronized (stateLock) {
            current = thread;
        }
        if (current != null) {
            try {
                current.join(TimeUnit.SECONDS.toMillis(3));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("DealJournal 停机等待被中断", e);
            }
            if (current.isAlive()) {
                throw new IllegalStateException("DealJournal 尚未退出，不能恢复撮合");
            }
        }
        synchronized (stateLock) {
            halted = false;
        }
    }

    public void stop() {
        Thread current;
        synchronized (stateLock) {
            accepting = false;
            current = thread;
        }
        if (current == null) {
            return;
        }
        log.info("DealJournal 停机排空开始: pendingDrafts={}", pendingDrafts.get());
        try {
            current.join(TimeUnit.SECONDS.toMillis(3));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (current.isAlive()) {
            log.warn("DealJournal 3 秒内未排空，剩余草稿 {} 笔", queue.size());
        } else {
            log.info("DealJournal 停机排空完成: pendingDrafts={}", pendingDrafts.get());
        }
    }

    public void halt(String reason) {
        synchronized (stateLock) {
            if (halted) {
                return;
            }
            halted = true;
            accepting = false;
            int discarded = queue.size();
            queue.clear();
            pendingDrafts.addAndGet(-discarded);
        }
        log.error("DealJournal fail-stop: {}", reason, new IllegalStateException(reason));
        try {
            alertNotifier.send("DealJournal fail-stop", reason);
        } catch (Exception e) {
            log.warn("fail-stop 告警外发异常", e);
        }
        try {
            haltHandler.accept(reason);
        } catch (Exception e) {
            log.error("fail-stop 广播异常", e);
        }
    }

    public boolean isHalted() {
        return halted;
    }

    public boolean isAlive() {
        synchronized (stateLock) {
            return thread != null && thread.isAlive();
        }
    }

    public int pending() {
        return pendingDrafts.get();
    }

    public int queueSize() {
        return queue.size();
    }

    public boolean awaitIdle(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (pending() != 0 && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return pending() == 0;
    }

    private void run() {
        while (accepting || !queue.isEmpty()) {
            try {
                awaitIfPaused();
                if (halted) {
                    return;
                }
                DealDraft first;
                synchronized (stateLock) {
                    if (halted) {
                        return;
                    }
                    first = queue.poll();
                }
                if (first == null) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
                    continue;
                }
                List<DealDraft> batch = new ArrayList<>(properties.getJournal().getBatchSize());
                batch.add(first);
                try {
                    synchronized (stateLock) {
                        queue.drainTo(batch, properties.getJournal().getBatchSize() - 1);
                    }
                    if (batch.size() < properties.getJournal().getBatchSize()
                            && properties.getJournal().getLingerMs() > 0) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(properties.getJournal().getLingerMs()));
                        synchronized (stateLock) {
                            queue.drainTo(batch, properties.getJournal().getBatchSize() - batch.size());
                        }
                    }
                    processBatch(batch);
                } finally {
                    pendingDrafts.addAndGet(-batch.size());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.error("DealJournal 循环异常，进入 fail-stop", e);
                halt("DealJournal loop failure: " + e.getMessage());
                return;
            }
        }
    }

    private void awaitIfPaused() throws InterruptedException {
        while (!halted && testHooks != null && testHooks.isJournalPaused()) {
            Thread.sleep(5);
        }
    }

    private void processBatch(List<DealDraft> batch) throws InterruptedException {
        if (halted) {
            return;
        }
        List<String> dealNos = batch.stream().map(d -> d.context().dealNo()).toList();
        if (new HashSet<>(dealNos).size() != dealNos.size()) {
            halt("同一批次出现重复 dealNo");
            return;
        }
        int maxAttempts = properties.getJournal().getRetry() + 1;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            awaitIfPaused();
            if (halted) {
                return;
            }
            Timer.Sample sample = stats.startFactCommit();
            Exception failure = null;
            try {
                if (testHooks != null && testHooks.consumeCommitFailure()) {
                    throw new BizException(ErrorCode.SYSTEM_BUSY, "[test-mode] DealJournal 提交失败");
                }
                transactionTemplate.execute(status -> {
                    commitBatch(batch);
                    return null;
                });
            } catch (Exception e) {
                failure = e;
            }
            if (failure == null) {
                stats.recordFactCommitBatch(dealNos, sample, "success");
                completeCommitted(batch);
                return;
            }

            Existence existence;
            try {
                existence = classify(batch);
            } catch (Exception queryFailure) {
                log.warn("成交存在性查询失败，将按同 dealNo 有限重试, attempt={}", attempt, queryFailure);
                existence = Existence.UNKNOWN;
            }
            if (existence == Existence.ALL) {
                stats.recordFactCommitBatch(dealNos, sample, "duplicate");
                log.warn("提交结果不确定但全部成交已存在，按已提交继续, attempt={}", attempt, failure);
                completeCommitted(batch);
                return;
            }
            stats.recordFactCommitBatch(dealNos, sample, "error");
            if (existence == Existence.PARTIAL) {
                halt("成交批次部分存在，单事务原子性被破坏: " + dealNos);
                return;
            }
            if (attempt + 1 < maxAttempts) {
                log.warn("成交批次未提交，同 dealNo 重试, attempt={}, dealNos={}", attempt, dealNos, failure);
                continue;
            }
            halt("成交批次重试耗尽: " + dealNos + ", cause=" + failure.getMessage());
            return;
        }
    }

    private Existence classify(List<DealDraft> batch) {
        List<String> dealNos = batch.stream().map(d -> d.context().dealNo()).toList();
        Set<String> existing = new HashSet<>(dealRecordMapper.selectExistingDealNos(dealNos));
        if (existing.containsAll(dealNos)) {
            return Existence.ALL;
        }
        return existing.isEmpty() ? Existence.NONE : Existence.PARTIAL;
    }

    private void commitBatch(List<DealDraft> batch) {
        LocalDateTime now = LocalDateTime.now(TradeCalendar.ZONE);
        List<DealRecord> records = new ArrayList<>(batch.size());
        List<DealBookingTask> tasks = new ArrayList<>(batch.size() * 2);
        Map<String, QuoteTotal> quoteTotals = new TreeMap<>();
        Set<String> orderNos = new TreeSet<>();
        for (DealDraft draft : batch) {
            DealContext ctx = draft.context();
            BigDecimal amount = Amounts.round2(ctx.dealPrice().multiply(BigDecimal.valueOf(ctx.dealQty())));
            records.add(toRecord(ctx, amount, now));
            tasks.add(toTask(ctx, DealBookingTask.SIDE_BUY, ctx.buyerOrderNo(), ctx.buyerUserId(), now));
            tasks.add(toTask(ctx, DealBookingTask.SIDE_SELL, ctx.sellerOrderNo(), ctx.sellerUserId(), now));
            quoteTotals.computeIfAbsent(ctx.stockCode(), k -> new QuoteTotal()).add(ctx.dealQty(), amount);
            orderNos.add(ctx.buyerOrderNo());
            orderNos.add(ctx.sellerOrderNo());
        }
        if (perfProperties.isJournalBatchOpenLock()) {
            List<String> locked = tradeOrderMapper.lockOpenOrders(orderNos);
            if (locked.size() != orderNos.size()) {
                Set<String> lockedSet = new HashSet<>(locked);
                String missing = orderNos.stream().filter(orderNo -> !lockedSet.contains(orderNo))
                        .findFirst().orElse("unknown");
                throw new BizException(ErrorCode.MATCH_CONFLICT, "订单已终态，成交批次放弃落库: " + missing);
            }
        } else {
            for (String orderNo : orderNos) {
                if (tradeOrderMapper.touchOpenOrder(orderNo) != 1) {
                    throw new BizException(ErrorCode.MATCH_CONFLICT, "订单已终态，成交批次放弃落库: " + orderNo);
                }
            }
        }
        if (dealRecordMapper.insertBatch(records) != records.size()) {
            throw new IllegalStateException("成交批次插入行数不一致");
        }
        if (bookingTaskMapper.insertBatch(tasks) != tasks.size()) {
            throw new IllegalStateException("记账任务批次插入行数不一致");
        }
        for (Map.Entry<String, QuoteTotal> entry : quoteTotals.entrySet()) {
            QuoteTotal total = entry.getValue();
            if (stockQuoteMapper.accumulateDeal(entry.getKey(), total.qty, total.amount) != 1) {
                throw new BizException(ErrorCode.PARAM_ERROR, "行情不存在: " + entry.getKey());
            }
            eventPublisher.publishEvent(new QuoteChangedEvent(entry.getKey()));
        }
    }

    private DealRecord toRecord(DealContext ctx, BigDecimal amount, LocalDateTime now) {
        DealRecord record = new DealRecord();
        record.setId(IdWorker.getId());
        record.setDealNo(ctx.dealNo());
        record.setStockCode(ctx.stockCode());
        record.setDealPrice(ctx.dealPrice());
        record.setDealQty(ctx.dealQty());
        record.setDealAmount(amount);
        record.setBuyerOrderNo(ctx.buyerOrderNo());
        record.setSellerOrderNo(ctx.sellerOrderNo());
        record.setBuyerUserId(ctx.buyerUserId());
        record.setSellerUserId(ctx.sellerUserId());
        record.setDealSeq(ctx.dealSeq());
        record.setDealTime(now);
        return record;
    }

    private DealBookingTask toTask(DealContext ctx, int side, String orderNo, Long userId, LocalDateTime now) {
        DealBookingTask task = new DealBookingTask();
        task.setId(IdWorker.getId());
        task.setDealNo(ctx.dealNo());
        task.setSide(side);
        task.setOrderNo(orderNo);
        task.setUserId(userId);
        task.setStatus(DealBookingTask.STATUS_PENDING);
        task.setAttemptCount(0);
        task.setCreateTime(now);
        task.setUpdateTime(now);
        return task;
    }

    private void completeCommitted(List<DealDraft> batch) throws InterruptedException {
        if (halted) {
            return;
        }
        for (DealDraft draft : batch) {
            try {
                notifier.onDealCommitted(draft.context(), () -> !halted && accepting);
            } catch (Exception e) {
                log.warn("成交通知异常，记账任务补偿兜底, dealNo={}", draft.context().dealNo(), e);
            }
        }
        Map<Integer, List<DealDraft>> byStripe = batch.stream()
                .collect(Collectors.groupingBy(DealDraft::sourceStripe, TreeMap::new, Collectors.toList()));
        for (Map.Entry<Integer, List<DealDraft>> entry : byStripe.entrySet()) {
            JournalAckCmd ack = toAck(entry.getKey(), entry.getValue());
            if (!deliverAck(ack)) {
                if (!accepting || halted) {
                    return;
                }
                halt("成交已提交但 Ack 无法送达, stripe=" + entry.getKey());
                return;
            }
        }
    }

    private JournalAckCmd toAck(int stripe, List<DealDraft> drafts) {
        Map<String, JournalAckCmd.JournalAckLeg> legs = new LinkedHashMap<>();
        long maxSeq = 0;
        String traceId = null;
        for (DealDraft draft : drafts) {
            DealContext ctx = draft.context();
            addLeg(legs, ctx.buyerOrderNo(), ctx.stockCode(), ctx.dealQty());
            addLeg(legs, ctx.sellerOrderNo(), ctx.stockCode(), ctx.dealQty());
            maxSeq = Math.max(maxSeq, ctx.dealSeq());
            if (traceId == null && draft.traceId() != null) {
                traceId = draft.traceId();
            }
        }
        return new JournalAckCmd(stripe, List.copyOf(legs.values()), maxSeq, traceId);
    }

    private void addLeg(Map<String, JournalAckCmd.JournalAckLeg> legs,
                        String orderNo, String stockCode, long qty) {
        String key = stockCode + "\u0000" + orderNo;
        JournalAckCmd.JournalAckLeg previous = legs.get(key);
        legs.put(key, new JournalAckCmd.JournalAckLeg(orderNo, stockCode,
                qty + (previous == null ? 0 : previous.qty())));
    }

    private boolean deliverAck(JournalAckCmd ack) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ACK_TIMEOUT_MS);
        while (!halted) {
            if (testHooks != null && testHooks.isAckPaused()) {
                if (!accepting) {
                    return false;
                }
                testHooks.markAckPaused();
                Thread.sleep(10);
                continue;
            }
            if (ackSink.submit(ack)) {
                return true;
            }
            if (System.nanoTime() >= deadline) {
                return false;
            }
            Thread.sleep(10);
        }
        return false;
    }

    @FunctionalInterface
    public interface AckSink {
        boolean submit(JournalAckCmd command);
    }

    private enum Existence {
        ALL, NONE, PARTIAL, UNKNOWN
    }

    private static final class QuoteTotal {
        private long qty;
        private BigDecimal amount = BigDecimal.ZERO;

        private void add(long qty, BigDecimal amount) {
            this.qty += qty;
            this.amount = this.amount.add(amount);
        }
    }
}
