package com.stocksim.match.engine;

import com.stocksim.common.BizNoGenerator;
import com.stocksim.match.book.BookOrder;
import com.stocksim.match.book.InMemoryOrderBook;
import com.stocksim.match.book.OrderBook;
import com.stocksim.match.notify.DealNotify;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.service.OrderCancelCore;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

final class StockMatchWorker implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(StockMatchWorker.class);

    private final int stripe;
    private final BlockingQueue<MatchCommand> queue;
    private final Map<String, OrderBook> books = new HashMap<>();
    private final AtomicInteger outstanding = new AtomicInteger();
    private final OrderRegistry registry;
    private final StockStatusReader stockStatusReader;
    private final DealNotify dealNotify;
    private final BizNoGenerator bizNoGenerator;
    private final DealSeq dealSeq;
    private final OrderCancelCore cancelCore;
    private final MatchStats stats;
    private final OpenOrderReader openOrderReader;
    private volatile boolean haltRequested;
    private Thread thread;

    StockMatchWorker(int stripe, int queueCapacity, OrderRegistry registry, StockStatusReader stockStatusReader,
                     DealNotify dealNotify, BizNoGenerator bizNoGenerator, DealSeq dealSeq,
                     OrderCancelCore cancelCore, MatchStats stats, OpenOrderReader openOrderReader) {
        this.stripe = stripe;
        this.queue = new ArrayBlockingQueue<>(queueCapacity);
        this.registry = registry;
        this.stockStatusReader = stockStatusReader;
        this.dealNotify = dealNotify;
        this.bizNoGenerator = bizNoGenerator;
        this.dealSeq = dealSeq;
        this.cancelCore = cancelCore;
        this.stats = stats;
        this.openOrderReader = openOrderReader;
    }

    void restore(BookOrder order) {
        book(order.getStockCode()).add(order);
        registry.add(order.getOrderNo());
    }

    boolean submit(MatchCommand command) {
        outstanding.incrementAndGet();
        if (!queue.offer(command)) {
            outstanding.decrementAndGet();
            return false;
        }
        return true;
    }

    void requestHalt() {
        haltRequested = true;
    }

    void start() {
        haltRequested = false;
        thread = new Thread(this, "match-stripe-" + stripe);
        thread.setDaemon(true);
        thread.start();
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

    boolean awaitIdle(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (outstanding.get() != 0 && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return outstanding.get() == 0;
    }

    void clear() {
        books.clear();
    }

    OrderBook book(String stockCode) {
        return books.computeIfAbsent(stockCode, k -> new InMemoryOrderBook());
    }

    @Override
    public void run() {
        while (true) {
            try {
                MatchCommand command = queue.poll(100, TimeUnit.MILLISECONDS);
                if (command != null) {
                    process(command);
                } else if (haltRequested && queue.isEmpty()) {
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
                case MatchCommand.HaltCmd ignored -> haltRequested = true;
                case MatchCommand.ResumeCmd ignored -> haltRequested = false;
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
        if (snapshot.qty() <= 0) {
            return;
        }
        OrderBook book = book(snapshot.stockCode());
        if (!book.contains(snapshot.orderNo())) {
            book.add(new BookOrder(snapshot.orderId(), snapshot.orderNo(), snapshot.userId(),
                    snapshot.stockCode(), snapshot.direction(), snapshot.price(), snapshot.qty(),
                    snapshot.createTime()));
            registry.add(snapshot.orderNo());
        }
        matchLoop(snapshot.stockCode());
    }

    private void onSweep(MatchCommand.SweepOrderCmd command) {
        OrderBook book = book(command.stockCode());
        if (!book.contains(command.orderNo())) {
            BookOrder order = openOrderReader.load(command.orderNo());
            if (order == null) {
                return;
            }
            book.add(order);
            registry.add(command.orderNo());
        }
        matchLoop(command.stockCode());
    }

    private void matchLoop(String stockCode) {
        Timer.Sample sample = stats.startLoop();
        try {
            OrderBook book = book(stockCode);
            boolean active = stockStatusReader.isTradable(stockCode);
            StockMatchCore.match(book, () -> active,
                    candidate -> DealExecutor.execute(dealNotify, bizNoGenerator, dealSeq, stockCode,
                            candidate.bid(), candidate.ask(), candidate.price(), candidate.qty()),
                    candidate -> {
                        book.reduce(candidate.bid(), candidate.qty());
                        book.reduce(candidate.ask(), candidate.qty());
                        if (candidate.bid().getRemainQty() <= 0) {
                            registry.remove(candidate.bid().getOrderNo());
                        }
                        if (candidate.ask().getRemainQty() <= 0) {
                            registry.remove(candidate.ask().getOrderNo());
                        }
                    });
        } catch (Exception e) {
            log.error("撮合循环异常, 留单待补触发, stockCode={}", stockCode, e);
        } finally {
            stats.recordLoop(sample);
        }
    }

    private void onCancel(MatchCommand.CancelCmd command) {
        try {
            OrderResponse response = cancelCore.cancel(command.userId(), command.orderNo());
            remove(command.stockCode(), command.orderNo());
            command.future().complete(response);
        } catch (Exception e) {
            command.future().completeExceptionally(e);
        }
    }

    private void onExpire(MatchCommand.ExpireCmd command) {
        try {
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
    }
}
