package com.stocksim.mq;

import com.stocksim.common.properties.BookingBatchProperties;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.engine.MatchStats;
import com.stocksim.match.service.DealBookingBatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 批次 B 本地记账执行器：每股票单 lane、单线程按 dealSeq 顺序攒微批，每批一个批量记账事务。
 * 消费者只有入队成功才 ACK；队列满返回 false 由 MQ 重试，不静默丢弃。
 * 批次非确定性失败本地退避重试，耗尽后丢弃本地批次并计数，DB 任务仍为 1 由补偿恢复。
 */
@Component
@ConditionalOnProperty(prefix = "stocksim.match", name = "engine", havingValue = "striped", matchIfMissing = true)
public class BookingBatchExecutor {

    private static final Logger log = LoggerFactory.getLogger(BookingBatchExecutor.class);

    private final BookingBatchProperties properties;
    private final DealBookingBatchService batchService;
    private final MatchStats stats;
    private final ObjectProvider<MqTestHooks> testHooks;
    private final ConcurrentHashMap<String, Lane> lanes = new ConcurrentHashMap<>();
    /** dealNo 首次入队到整批终态之间去重；崩溃后由 DB 待记账任务恢复。 */
    private final ConcurrentHashMap.KeySetView<String, Boolean> inflightDealNos = ConcurrentHashMap.newKeySet();
    private final AtomicInteger totalDepth = new AtomicInteger();
    private volatile boolean closing;

    public BookingBatchExecutor(BookingBatchProperties properties, DealBookingBatchService batchService,
                                MatchStats stats, ObjectProvider<MqTestHooks> testHooks) {
        this.properties = properties;
        this.batchService = batchService;
        this.stats = stats;
        this.testHooks = testHooks;
    }

    /** 入队并等待异步批量记账；重复通知可直接 ACK，false 表示队列已满必须让 MQ 重试。 */
    public boolean submit(DealContext ctx) {
        if (!inflightDealNos.add(ctx.dealNo())) {
            stats.batchDuplicateInflight();
            return true;
        }
        Entry entry = new Entry(ctx, System.nanoTime());
        while (true) {
            Lane lane = lanes.computeIfAbsent(ctx.stockCode(), this::newLane);
            if (lane.enqueue(entry)) {
                totalDepth.incrementAndGet();
                stats.batchEnqueue(true);
                stats.batchQueue(totalDepth.get(), oldestAgeMs());
                return true;
            }
            if (lane.isRetired()) {
                lanes.remove(ctx.stockCode(), lane);
                continue;
            }
            inflightDealNos.remove(ctx.dealNo());
            stats.batchEnqueue(false);
            return false;
        }
    }

    private Lane newLane(String stockCode) {
        Lane lane = new Lane(new ArrayBlockingQueue<>(properties.getQueueCapacity()));
        Thread thread = new Thread(() -> runLane(stockCode, lane), "booking-lane-" + stockCode);
        thread.setDaemon(true);
        thread.start();
        return lane;
    }

    private void runLane(String stockCode, Lane lane) {
        try {
            while (!closing) {
                Entry first = lane.queue.poll(properties.getIdleTimeoutMs(), TimeUnit.MILLISECONDS);
                if (first == null) {
                    if (lane.retireIfEmpty()) {
                        lanes.remove(stockCode, lane);
                        return;
                    }
                    continue;
                }
                totalDepth.decrementAndGet();
                stats.batchQueue(totalDepth.get(), oldestAgeMs());
                List<Entry> entries = drain(lane, first);
                try {
                    flush(stockCode, entries);
                } finally {
                    for (Entry entry : entries) {
                        inflightDealNos.remove(entry.ctx.dealNo());
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.error("本地记账 lane 异常退出, stockCode={}", stockCode, e);
        } finally {
            if (lane.retireIfEmpty()) {
                lanes.remove(stockCode, lane);
            }
        }
    }

    private List<Entry> drain(Lane lane, Entry first) throws InterruptedException {
        List<Entry> entries = new ArrayList<>(Math.min(properties.getMaxSize(), 32));
        entries.add(first);
        long deadline = first.enqueuedAtNanos + TimeUnit.MILLISECONDS.toNanos(properties.getMaxWaitMs());
        while (entries.size() < properties.getMaxSize()) {
            long remain = deadline - System.nanoTime();
            Entry next = lane.queue.poll(Math.max(0, remain), TimeUnit.NANOSECONDS);
            if (next == null) {
                break;
            }
            totalDepth.decrementAndGet();
            entries.add(next);
        }
        stats.batchQueue(totalDepth.get(), oldestAgeMs());
        return entries;
    }

    private void flush(String stockCode, List<Entry> entries) {
        // 同股票按 dealSeq 严格递增；重复投递同批只记一次
        Map<String, Entry> deduped = new LinkedHashMap<>();
        for (Entry entry : entries) {
            deduped.putIfAbsent(entry.ctx.dealNo(), entry);
        }
        List<Entry> batch = new ArrayList<>(deduped.values());
        batch.sort((a, b) -> Long.compare(a.ctx.dealSeq(), b.ctx.dealSeq()));
        List<DealContext> contexts = batch.stream().map(Entry::ctx).toList();
        stats.recordBatchWait(Math.max(0, System.nanoTime() - entries.get(0).enqueuedAtNanos));
        stats.recordBatchSize(batch.size());
        stats.batchFlush(batch.size() >= properties.getMaxSize() ? "size" : "wait");

        MqTestHooks hooks = testHooks.getIfAvailable();
        if (hooks != null && hooks.isBatchFlushPaused()) {
            try {
                hooks.awaitBatchGate();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }

        int attempts = Math.max(0, properties.getRetryAttempts());
        for (int attempt = 0; ; attempt++) {
            try {
                long start = System.nanoTime();
                batchService.bookBatch(contexts);
                stats.recordBatchTx(System.nanoTime() - start);
                long now = System.nanoTime();
                for (Entry entry : batch) {
                    stats.recordEnqueueCommit(now - entry.enqueuedAtNanos);
                }
                return;
            } catch (RuntimeException e) {
                if (isDeadlock(e)) {
                    stats.batchDeadlock();
                }
                if (attempt >= attempts) {
                    stats.batchDropped();
                    log.error("微批记账重试耗尽，丢弃本地批次等待补偿恢复, stockCode={}, size={}",
                            stockCode, batch.size(), e);
                    return;
                }
                stats.batchRetry();
                log.warn("微批记账失败，退避后重试, stockCode={}, size={}, attempt={}",
                        stockCode, batch.size(), attempt + 1, e);
                try {
                    Thread.sleep(Math.max(1, properties.getRetryBackoffMs()));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private long oldestAgeMs() {
        long oldest = 0;
        for (Lane lane : lanes.values()) {
            Entry head = lane.queue.peek();
            if (head != null) {
                oldest = Math.max(oldest, System.nanoTime() - head.enqueuedAtNanos);
            }
        }
        return TimeUnit.NANOSECONDS.toMillis(oldest);
    }

    private static boolean isDeadlock(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof DeadlockLoserDataAccessException) {
                return true;
            }
        }
        return false;
    }

    private record Entry(DealContext ctx, long enqueuedAtNanos) {
    }

    private static final class Lane {
        private final BlockingQueue<Entry> queue;
        private volatile boolean retired;

        private Lane(BlockingQueue<Entry> queue) {
            this.queue = queue;
        }

        /** 与 retireIfEmpty 互斥：retire 后不再接收，提交方换新 lane */
        private synchronized boolean enqueue(Entry entry) {
            return !retired && queue.offer(entry);
        }

        private synchronized boolean retireIfEmpty() {
            if (!queue.isEmpty()) {
                return false;
            }
            retired = true;
            return true;
        }

        private boolean isRetired() {
            return retired;
        }
    }
}
