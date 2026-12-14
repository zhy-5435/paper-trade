package com.stocksim.order.coalesce;

import com.stocksim.common.BizException;
import com.stocksim.common.properties.AcceptGroupCommitProperties;
import com.stocksim.order.dto.CoalescedOrderRequest;
import com.stocksim.order.dto.CoalescedOrderResult;
import com.stocksim.order.dto.CreateOrderRequest;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.service.OrderService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * H2 受理端 group commit 协调器：独立 HTTP 下单请求在此攒批，整批一次 COMMIT，提交后才逐单完成响应。
 *
 * <p>语义红线：
 * <ul>
 *   <li>单协调线程 → 同用户请求天然按到达顺序执行（FIFO），批间无并发，配合 userId 升序加锁无死锁；</li>
 *   <li>队列有界，offer 失败返回 null 由调用方走原同步路径（背压=降级，不拒绝、不丢单）；</li>
 *   <li>业务失败逐单隔离（保存点），不连坐同批其他请求；</li>
 *   <li>系统异常整批回滚后逐单走原同步路径，requestId 幂等键兜底，不会重复下单；</li>
 *   <li>提交前崩溃 = 无响应且无订单，客户端幂等重试；提交后崩溃 = 订单已持久化，重试命中幂等。</li>
 * </ul>
 */
@Component
public class OrderAcceptCoalescer {

    private static final Logger log = LoggerFactory.getLogger(OrderAcceptCoalescer.class);

    private final AcceptGroupCommitProperties properties;
    private final OrderService orderService;
    private final ArrayBlockingQueue<Entry> queue;
    private final DistributionSummary batchSize;
    private final Timer batchWait;
    private final Timer batchTx;
    private final Counter enqueueCoalesced;
    private final Counter enqueueFallback;
    private final Counter batchFallback;
    private final AtomicInteger depth = new AtomicInteger();
    private volatile boolean running = true;
    private final Thread worker;

    public OrderAcceptCoalescer(AcceptGroupCommitProperties properties, OrderService orderService,
                                MeterRegistry registry) {
        this.properties = properties;
        this.orderService = orderService;
        this.queue = new ArrayBlockingQueue<>(Math.max(1, properties.getQueueCapacity()));
        this.batchSize = DistributionSummary.builder("accept.group.size")
                .description("H2 受理组批的单批订单数").register(registry);
        this.batchWait = Timer.builder("accept.group.wait")
                .description("H2 首单入队到批次开始执行的攒批等待").register(registry);
        this.batchTx = Timer.builder("accept.group.tx")
                .description("H2 组批事务耗时（含 COMMIT）").register(registry);
        this.enqueueCoalesced = Counter.builder("accept.group.enqueue").tag("result", "coalesced").register(registry);
        this.enqueueFallback = Counter.builder("accept.group.enqueue").tag("result", "queue_full_fallback").register(registry);
        this.batchFallback = Counter.builder("accept.group.fallback")
                .description("H2 组批系统异常后逐单同步降级的批次数").register(registry);
        Gauge.builder("accept.group.depth", depth, AtomicInteger::get)
                .description("H2 受理组批队列深度").register(registry);
        this.worker = new Thread(this::runLoop, "order-accept-coalescer");
        this.worker.setDaemon(true);
        // 开关关闭时不启动协调线程，下单路径与历史实现零差异
        if (properties.isEnabled()) {
            this.worker.start();
        }
    }

    public boolean isEnabled() {
        return properties.isEnabled();
    }

    /**
     * 提交一笔独立下单请求；返回 future 在整批 COMMIT 后完成。
     * 返回 null 表示队列已满，调用方必须走原同步路径（背压降级，语义不变）。
     */
    public CompletableFuture<OrderResponse> submit(Long userId, CreateOrderRequest request) {
        Entry entry = new Entry(userId, request, System.nanoTime());
        if (!queue.offer(entry)) {
            enqueueFallback.increment();
            return null;
        }
        depth.incrementAndGet();
        enqueueCoalesced.increment();
        return entry.future;
    }

    private void runLoop() {
        while (running) {
            Entry first;
            try {
                first = queue.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (first == null) {
                continue;
            }
            List<Entry> batch = new ArrayList<>(properties.getMaxSize());
            batch.add(first);
            depth.decrementAndGet();
            long deadline = System.nanoTime() + properties.getMaxWaitMs() * 1_000_000L;
            while (batch.size() < properties.getMaxSize()) {
                long remain = deadline - System.nanoTime();
                if (remain <= 0) {
                    break;
                }
                Entry next;
                try {
                    next = queue.poll(remain, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    process(batch);
                    return;
                }
                if (next == null) {
                    break;
                }
                batch.add(next);
                depth.decrementAndGet();
            }
            process(batch);
        }
    }

    private void process(List<Entry> batch) {
        batchSize.record(batch.size());
        batchWait.record(System.nanoTime() - batch.get(0).enqueuedAt, TimeUnit.NANOSECONDS);
        long startedAt = System.nanoTime();
        List<CoalescedOrderResult> results;
        try {
            results = orderService.createCoalesced(batch.stream()
                    .map(entry -> new CoalescedOrderRequest(entry.userId, entry.request)).toList());
        } catch (BizException e) {
            // 账户锁获取失败 / 非交易时段：降级重试也必然同样失败，直接按原错误语义逐条抛出
            batchTx.record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
            for (Entry entry : batch) {
                entry.future.completeExceptionally(e);
            }
            return;
        } catch (RuntimeException | Error e) {
            // 系统异常（连接/死锁/约束等）：整批已回滚，逐单走原同步路径，requestId 幂等兜底
            batchTx.record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
            batchFallback.increment();
            log.warn("[accept-group-commit] 批次系统异常，逐单降级同步受理, size={}", batch.size(), e);
            fallbackIndividually(batch);
            return;
        }
        batchTx.record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
        if (results.size() != batch.size()) {
            log.error("[accept-group-commit] 结果数与请求数不一致, results={} batch={}", results.size(), batch.size());
            fallbackIndividually(batch);
            return;
        }
        for (int i = 0; i < batch.size(); i++) {
            Entry entry = batch.get(i);
            CoalescedOrderResult result = results.get(i);
            if (result.isAccepted()) {
                entry.future.complete(result.response());
            } else {
                entry.future.completeExceptionally(result.failure());
            }
        }
    }

    /** 逐单走原同步单笔事务路径（含账户锁、指标切面与幂等语义），单条失败不影响其他单 */
    private void fallbackIndividually(List<Entry> batch) {
        for (Entry entry : batch) {
            try {
                entry.future.complete(orderService.createOrder(entry.userId, entry.request));
            } catch (RuntimeException | Error e) {
                entry.future.completeExceptionally(e);
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        worker.interrupt();
    }

    private static final class Entry {
        private final Long userId;
        private final CreateOrderRequest request;
        private final long enqueuedAt;
        private final CompletableFuture<OrderResponse> future = new CompletableFuture<>();

        private Entry(Long userId, CreateOrderRequest request, long enqueuedAt) {
            this.userId = userId;
            this.request = request;
            this.enqueuedAt = enqueuedAt;
        }
    }
}