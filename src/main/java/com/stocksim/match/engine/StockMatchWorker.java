package com.stocksim.match.engine;

import com.stocksim.common.BizException;
import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.ErrorCode;
import com.stocksim.match.book.BookOrder;
import com.stocksim.match.book.InMemoryOrderBook;
import com.stocksim.match.book.OrderBook;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.service.OrderCancelCore;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

final class StockMatchWorker implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(StockMatchWorker.class);

    private final int stripe;
    private final BlockingQueue<MatchCommand> queue;
    private final Map<String, OrderBook> books = new HashMap<>();
    private final Map<String, Integer> stockStatuses = new ConcurrentHashMap<>();
    private final Map<String, PendingFact> pendingFacts = new HashMap<>();
    private final Set<String> ownedOrders = new HashSet<>();
    private final AtomicInteger outstanding = new AtomicInteger();
    private final Object lifecycleLock = new Object();
    private final OrderRegistry registry;
    private final StockStatusReader stockStatusReader;
    private final DealJournal journal;
    private final BizNoGenerator bizNoGenerator;
    private final DealSeq dealSeq;
    private final OrderCancelCore cancelCore;
    private final MatchStats stats;
    private final OpenOrderReader openOrderReader;
    private final MatchTestHooks testHooks;
    private volatile boolean haltRequested;
    private volatile boolean failStopRequested;
    private Thread thread;

    StockMatchWorker(int stripe, int queueCapacity, OrderRegistry registry, StockStatusReader stockStatusReader,
                     DealJournal journal, BizNoGenerator bizNoGenerator, DealSeq dealSeq,
                     OrderCancelCore cancelCore, MatchStats stats, OpenOrderReader openOrderReader,
                     MatchTestHooks testHooks) {
        this.stripe = stripe;
        this.queue = new ArrayBlockingQueue<>(queueCapacity);
        this.registry = registry;
        this.stockStatusReader = stockStatusReader;
        this.journal = journal;
        this.bizNoGenerator = bizNoGenerator;
        this.dealSeq = dealSeq;
        this.cancelCore = cancelCore;
        this.stats = stats;
        this.openOrderReader = openOrderReader;
        this.testHooks = testHooks;
    }

    void restore(BookOrder order) {
        book(order.getStockCode()).add(order);
        registry.add(order.getOrderNo());
        ownedOrders.add(order.getOrderNo());
    }

    void updateStatus(String stockCode, Integer status) {
        if (status == null) {
            stockStatuses.remove(stockCode);
        } else {
            stockStatuses.put(stockCode, status);
        }
    }

    void seedStatuses(Map<String, Integer> statuses) {
        statuses.forEach((stockCode, status) -> {
            if (status != null) {
                stockStatuses.put(stockCode, status);
            }
        });
    }

    boolean submit(MatchCommand command) {
        synchronized (lifecycleLock) {
            if (haltRequested || failStopRequested) {
                return false;
            }
            outstanding.incrementAndGet();
            if (!queue.offer(command)) {
                outstanding.decrementAndGet();
                return false;
            }
            return true;
        }
    }

    void requestHalt() {
        synchronized (lifecycleLock) {
            haltRequested = true;
        }
    }

    void requestFailStop() {
        synchronized (lifecycleLock) {
            failStopRequested = true;
            haltRequested = true;
        }
    }

    void start() {
        synchronized (lifecycleLock) {
            if (thread != null && thread.isAlive()) {
                throw new IllegalStateException("stripe worker 尚未退出，不能重复启动");
            }
            haltRequested = false;
            failStopRequested = false;
            thread = new Thread(this, "match-stripe-" + stripe);
            thread.setDaemon(true);
            thread.start();
        }
    }

    boolean isAlive() {
        return thread != null && thread.isAlive();
    }

    int stripe() {
        return stripe;
    }

    Thread thread() {
        return thread;
    }

    int queueSize() {
        return queue.size();
    }

    int outstanding() {
        return outstanding.get();
    }

    long pendingFactTotal() {
        return pendingFacts.values().stream().mapToLong(PendingFact::qty).sum();
    }

    long pendingFactQty(String orderNo) {
        PendingFact pending = pendingFacts.get(orderNo);
        return pending == null ? 0 : pending.qty();
    }

    boolean awaitCommands(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (outstanding.get() != 0 && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return outstanding.get() == 0;
    }

    boolean awaitIdle(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while ((outstanding.get() != 0 || !pendingFacts.isEmpty()) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return outstanding.get() == 0 && pendingFacts.isEmpty();
    }

    void clear() {
        synchronized (lifecycleLock) {
            if (isAlive()) {
                throw new IllegalStateException("stripe worker 尚未退出，不能清空盘口");
            }
            discardQueue();
            if (outstanding.get() != 0) {
                throw new IllegalStateException("stripe worker 仍有未完成命令，不能清空盘口");
            }
            clearState();
        }
    }

    OrderBook book(String stockCode) {
        return books.computeIfAbsent(stockCode, k -> new InMemoryOrderBook());
    }

    @Override
    public void run() {
        while (true) {
            if (failStopRequested) {
                discardQueue();
                clearState();
                return;
            }
            try {
                MatchCommand command = queue.poll(100, TimeUnit.MILLISECONDS);
                if (command != null) {
                    while (testHooks != null && testHooks.isWorkerPaused()
                            && !haltRequested && !failStopRequested) {
                        try {
                            testHooks.awaitWorkerGate(100);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            discard(command);
                            return;
                        }
                    }
                    if (failStopRequested || (haltRequested && !(command instanceof JournalAckCmd))) {
                        discard(command);
                        discardQueue();
                        if (failStopRequested) {
                            clearState();
                        }
                        return;
                    }
                    process(command);
                } else if (haltRequested && queue.isEmpty()) {
                    if (failStopRequested) {
                        clearState();
                    }
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.error("撮合命令执行异常, stripe={}", stripe, e);
            }
        }
    }

    private void discardQueue() {
        MatchCommand command;
        while ((command = queue.poll()) != null) {
            discard(command);
        }
    }

    private void discard(MatchCommand command) {
        if (command instanceof MatchCommand.CancelCmd cancel) {
            cancel.future().completeExceptionally(
                    new BizException(ErrorCode.MATCH_CONFLICT, "撮合器已停机，请重试"));
        } else if (command instanceof MatchCommand.ExpireCmd expire) {
            expire.future().complete(false);
        } else if (command instanceof MatchCommand.BarrierCmd barrier) {
            barrier.future().completeExceptionally(new IllegalStateException("撮合器已停机"));
        }
        outstanding.decrementAndGet();
    }

    private void process(MatchCommand command) {
        Map<String, String> previous = MDC.getCopyOfContextMap();
        if (command.traceId() != null && !command.traceId().isBlank()) {
            MDC.put("traceId", command.traceId());
        } else {
            MDC.remove("traceId");
        }
        try {
            switch (command) {
                case MatchCommand.NewOrderCmd newOrder -> onNewOrder(newOrder.order());
                case MatchCommand.SweepOrderCmd sweep -> onSweep(sweep);
                case MatchCommand.CancelCmd cancel -> onCancel(cancel);
                case MatchCommand.ExpireCmd expire -> onExpire(expire);
                case MatchCommand.TickCmd ignored -> matchLoop(ignored.stockCode());
                case MatchCommand.StatusCmd status -> {
                    updateStatus(status.stockCode(), status.status());
                    if (Integer.valueOf(1).equals(status.status())) {
                        matchLoop(status.stockCode());
                    }
                }
                case MatchCommand.BarrierCmd barrier -> barrier.future().complete(null);
                case MatchCommand.HaltCmd ignored -> {
                    clearState();
                    haltRequested = true;
                    failStopRequested = true;
                }
                case MatchCommand.ResumeCmd ignored -> {
                    haltRequested = false;
                    failStopRequested = false;
                }
                case JournalAckCmd ack -> onJournalAck(ack);
            }
        } finally {
            outstanding.decrementAndGet();
            if (previous == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(previous);
            }
        }
    }

    private void onNewOrder(OrderSnapshot snapshot) {
        if (snapshot.qty() <= 0 || pendingFactQty(snapshot.orderNo()) > 0) {
            return;
        }
        OrderBook book = book(snapshot.stockCode());
        if (!book.contains(snapshot.orderNo())) {
            book.add(new BookOrder(snapshot.orderId(), snapshot.orderNo(), snapshot.userId(),
                    snapshot.stockCode(), snapshot.direction(), snapshot.price(), snapshot.qty(),
                    snapshot.createTime()));
            registry.add(snapshot.orderNo());
            ownedOrders.add(snapshot.orderNo());
        }
        matchLoop(snapshot.stockCode());
    }

    private void onSweep(MatchCommand.SweepOrderCmd command) {
        if (pendingFactQty(command.orderNo()) > 0) {
            return;
        }
        OrderBook book = book(command.stockCode());
        if (!book.contains(command.orderNo())) {
            BookOrder order = openOrderReader.load(command.orderNo());
            if (order == null) {
                return;
            }
            book.add(order);
            registry.add(command.orderNo());
            ownedOrders.add(command.orderNo());
        }
        matchLoop(command.stockCode());
    }

    private void matchLoop(String stockCode) {
        Timer.Sample sample = stats.startLoop();
        try {
            OrderBook book = book(stockCode);
            boolean active = isTradable(stockCode);
            StockMatchCore.match(book, () -> active, candidate -> {
                String dealNo = bizNoGenerator.dealNo();
                long seq = dealSeq.next();
                DealDraft draft = new DealDraft(new DealContext(dealNo, seq, stockCode,
                        candidate.price(), candidate.qty(), candidate.bid().getOrderNo(),
                        candidate.ask().getOrderNo(), candidate.bid().getUserId(), candidate.ask().getUserId()),
                        stripe, System.nanoTime(), MDC.get("traceId"));
                return journal.offer(draft);
            }, candidate -> {
                book.reduce(candidate.bid(), candidate.qty());
                book.reduce(candidate.ask(), candidate.qty());
                addPending(candidate.bid(), candidate.qty());
                addPending(candidate.ask(), candidate.qty());
            });
        } catch (Exception e) {
            log.error("撮合循环异常, 留单待补触发, stockCode={}", stockCode, e);
        } finally {
            stats.recordLoop(sample);
        }
    }

    private boolean isTradable(String stockCode) {
        Integer status = stockStatuses.get(stockCode);
        if (status != null) {
            return status == 1;
        }
        boolean tradable = stockStatusReader.isTradable(stockCode);
        if (tradable) {
            stockStatuses.put(stockCode, 1);
        }
        return tradable;
    }

    private void addPending(BookOrder order, long qty) {
        pendingFacts.compute(order.getOrderNo(), (orderNo, current) -> current == null
                ? new PendingFact(order, qty)
                : new PendingFact(current.order(), current.qty() + qty));
    }

    private void onJournalAck(JournalAckCmd ack) {
        dealSeq.commit(ack.maxSeq());
        for (JournalAckCmd.JournalAckLeg leg : ack.legs()) {
            PendingFact pending = pendingFacts.get(leg.orderNo());
            if (pending == null) {
                continue;
            }
            long remaining = pending.qty() - leg.qty();
            if (remaining > 0) {
                pendingFacts.put(leg.orderNo(), new PendingFact(pending.order(), remaining));
                continue;
            }
            pendingFacts.remove(leg.orderNo());
            if (!book(leg.stockCode()).contains(leg.orderNo())) {
                registry.remove(leg.orderNo());
                ownedOrders.remove(leg.orderNo());
            }
        }
    }

    private void onCancel(MatchCommand.CancelCmd command) {
        try {
            if (pendingFactQty(command.orderNo()) > 0) {
                throw new BizException(ErrorCode.MATCH_CONFLICT, "存在在途成交草稿，请稍后重试撤单");
            }
            OrderResponse response = cancelCore.cancel(command.userId(), command.orderNo());
            remove(command.stockCode(), command.orderNo());
            command.future().complete(response);
        } catch (Exception e) {
            command.future().completeExceptionally(e);
        }
    }

    private void onExpire(MatchCommand.ExpireCmd command) {
        try {
            if (pendingFactQty(command.orderNo()) > 0) {
                command.future().complete(false);
                return;
            }
            boolean expired = cancelCore.expire(command.orderNo());
            if (expired) {
                remove(command.stockCode(), command.orderNo());
            }
            command.future().complete(expired);
        } catch (Exception e) {
            command.future().completeExceptionally(e);
        }
    }

    private void remove(String stockCode, String orderNo) {
        book(stockCode).remove(orderNo);
        registry.remove(orderNo);
        ownedOrders.remove(orderNo);
    }

    private void clearState() {
        books.clear();
        pendingFacts.clear();
        for (String orderNo : ownedOrders) {
            registry.remove(orderNo);
        }
        ownedOrders.clear();
    }

    private record PendingFact(BookOrder order, long qty) {
    }
}
