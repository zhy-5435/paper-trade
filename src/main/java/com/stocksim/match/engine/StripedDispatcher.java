package com.stocksim.match.engine;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stocksim.common.BizException;
import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.properties.MatchProperties;
import com.stocksim.match.book.BookOrder;
import com.stocksim.match.dto.OrderDealQty;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.event.OrderCreatedEvent;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.service.OrderCancelCore;
import com.stocksim.order.util.OrderStateMachine;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(prefix = "stocksim.match", name = "engine", havingValue = "striped")
public class StripedDispatcher implements MatchDispatcher, SmartLifecycle, ApplicationListener<ApplicationReadyEvent> {

    private static final Logger log = LoggerFactory.getLogger(StripedDispatcher.class);

    private final MatchProperties properties;
    private final OrderRegistry registry;
    private final TradeOrderMapper tradeOrderMapper;
    private final DealRecordMapper dealRecordMapper;
    private final StockStatusReader stockStatusReader;
    private final DealJournal dealJournal;
    private final BizNoGenerator bizNoGenerator;
    private final DealSeq dealSeq;
    private final OrderCancelCore cancelCore;
    private final MatchStats stats;
    private final StockMatchWorker[] workers;
    private final Set<String> activeStocks = ConcurrentHashMap.newKeySet();
    private volatile boolean running;
    private volatile boolean failStopped;

    public StripedDispatcher(MatchProperties properties, OrderRegistry registry,
                             TradeOrderMapper tradeOrderMapper, DealRecordMapper dealRecordMapper,
                             StockStatusReader stockStatusReader, DealJournal dealJournal,
                             BizNoGenerator bizNoGenerator, DealSeq dealSeq,
                             OrderCancelCore cancelCore, MatchStats stats, OpenOrderReader openOrderReader) {
        this.properties = properties;
        this.registry = registry;
        this.tradeOrderMapper = tradeOrderMapper;
        this.dealRecordMapper = dealRecordMapper;
        this.stockStatusReader = stockStatusReader;
        this.dealJournal = dealJournal;
        this.bizNoGenerator = bizNoGenerator;
        this.dealSeq = dealSeq;
        this.cancelCore = cancelCore;
        this.stats = stats;
        this.workers = new StockMatchWorker[properties.getStripes()];
        for (int i = 0; i < workers.length; i++) {
            workers[i] = new StockMatchWorker(i, properties.getQueueCapacity(), registry, stockStatusReader,
                    dealJournal, bizNoGenerator, dealSeq, cancelCore, stats, openOrderReader);
        }
        dealJournal.setAckSink(this::submitJournalAck);
        dealJournal.setHaltHandler(this::failStop);
    }

    @PostConstruct
    public void rebuild() {
        registry.clear();
        activeStocks.clear();
        for (StockMatchWorker worker : workers) {
            worker.clear();
        }
        Long max = dealRecordMapper.selectMaxDealSeq();
        dealSeq.init(max == null ? 0L : max);
        List<TradeOrder> openOrders = tradeOrderMapper.selectList(
                new LambdaQueryWrapper<TradeOrder>()
                        .in(TradeOrder::getStatus, OrderStateMachine.PENDING, OrderStateMachine.PARTIAL_FILLED)
                        .eq(TradeOrder::getDeleted, 0)
                        .orderByAsc(TradeOrder::getStockCode, TradeOrder::getCreateTime, TradeOrder::getId));
        Map<String, Long> dealQtyByOrder = new HashMap<>();
        for (OrderDealQty row : dealRecordMapper.selectOpenOrderDealQty()) {
            dealQtyByOrder.put(row.getOrderNo(), row.getDealQty() == null ? 0L : row.getDealQty());
        }
        int restored = 0;
        for (TradeOrder order : openOrders) {
            long remain = order.getEntrustQty() - dealQtyByOrder.getOrDefault(order.getOrderNo(), 0L);
            if (remain <= 0) {
                continue;
            }
            workerFor(order.getStockCode()).restore(new BookOrder(order.getId(), order.getOrderNo(),
                    order.getUserId(), order.getStockCode(), order.getDirection(), order.getEntrustPrice(),
                    remain, order.getCreateTime()));
            activeStocks.add(order.getStockCode());
            restored++;
        }
        log.info("striped 盘口重建完成: 挂单 {} 笔, 股票 {} 只, dealSeq={}",
                restored, activeStocks.size(), dealSeq.current());
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!running) {
            return;
        }
        for (String stockCode : activeStocks) {
            tick(stockCode);
        }
    }

    @Override
    public void dispatch(OrderCreatedEvent event) {
        activeStocks.add(event.stockCode());
        offer(new MatchCommand.NewOrderCmd(event.order(), MDC.get("traceId")));
    }

    @Override
    public void dispatchSweep(String stockCode, String orderNo) {
        activeStocks.add(stockCode);
        offer(new MatchCommand.SweepOrderCmd(stockCode, orderNo, MDC.get("traceId")));
    }

    @Override
    public void dispatchSweep(OrderSnapshot snapshot) {
        dispatchSweep(snapshot.stockCode(), snapshot.orderNo());
    }

    @Override
    public void tick(String stockCode) {
        activeStocks.add(stockCode);
        offer(new MatchCommand.TickCmd(stockCode, MDC.get("traceId")));
    }

    private void offer(MatchCommand command) {
        if (!running) {
            log.warn("撮合器未运行，命令留待 Sweeper, command={}", command.getClass().getSimpleName());
            return;
        }
        StockMatchWorker worker = command.stockCode() == null ? null : workerFor(command.stockCode());
        if (worker != null && !worker.submit(command)) {
            log.warn("撮合队列已满，命令留待 Sweeper, stripe={}, command={}",
                    worker.stripe(), command.getClass().getSimpleName());
        }
    }

    boolean submitJournalAck(JournalAckCmd command) {
        return workers[command.sourceStripe()].submit(command);
    }

    void failStop(String reason) {
        if (failStopped) {
            return;
        }
        failStopped = true;
        running = false;
        log.error("striped 撮合器 fail-stop: {}", reason);
        for (StockMatchWorker worker : workers) {
            worker.submit(new MatchCommand.HaltCmd(MDC.get("traceId")));
            worker.requestFailStop();
        }
    }

    @Override
    public boolean contains(String stockCode, String orderNo) {
        return registry.contains(orderNo);
    }

    @Override
    public boolean usesRegistry() {
        return true;
    }

    @Override
    public boolean isAsync() {
        return true;
    }

    @Override
    public CompletableFuture<OrderResponse> submitCancel(Long userId, String stockCode, String orderNo) {
        CompletableFuture<OrderResponse> future = new CompletableFuture<>();
        MatchCommand command = new MatchCommand.CancelCmd(orderNo, stockCode, userId, MDC.get("traceId"), future);
        if (!running || !workerFor(stockCode).submit(command)) {
            future.completeExceptionally(new BizException(ErrorCode.MATCH_CONFLICT, "撤单繁忙，请重试"));
        }
        return future;
    }

    @Override
    public CompletableFuture<Boolean> submitExpire(String stockCode, String orderNo) {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        MatchCommand command = new MatchCommand.ExpireCmd(orderNo, stockCode, MDC.get("traceId"), future);
        if (!running || !workerFor(stockCode).submit(command)) {
            future.completeExceptionally(new BizException(ErrorCode.MATCH_CONFLICT, "撤单繁忙，请重试"));
        }
        return future;
    }

    @Override
    public void removeFromBook(String stockCode, String orderNo) {
        throw new IllegalStateException("striped book can only be changed by its owner worker");
    }

    @Override
    public void drainAndHalt() {
        stop();
    }

    @Override
    public void resume() {
        if (failStopped) {
            resumeFromHalt();
            return;
        }
        start();
    }

    private void resumeFromHalt() {
        if (running) {
            return;
        }
        stopWorkers();
        rebuild();
        dealJournal.resumeFromHalt();
        failStopped = false;
        start();
        for (String stockCode : activeStocks) {
            tick(stockCode);
        }
        log.info("striped fail-stop 恢复完成: 重建后恢复撮合, 股票 {} 只", activeStocks.size());
    }

    @Override
    public MatchStats stats() {
        return stats;
    }

    @Override
    public void start() {
        if (running || failStopped || !dealJournal.start()) {
            return;
        }
        running = true;
        for (StockMatchWorker worker : workers) {
            worker.start();
        }
    }

    @Override
    public void stop() {
        if (!running) {
            return;
        }
        running = false;
        stopWorkers();
        dealJournal.stop();
    }

    private void stopWorkers() {
        for (StockMatchWorker worker : workers) {
            worker.requestHalt();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        for (StockMatchWorker worker : workers) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            while (worker.isAlive() && System.nanoTime() < deadline) {
                try {
                    worker.thread().join(TimeUnit.NANOSECONDS.toMillis(Math.max(1, remaining)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    boolean isFailStopped() {
        return failStopped;
    }

    long pending() {
        long pending = dealJournal.pending();
        for (StockMatchWorker worker : workers) {
            pending += worker.outstanding() + worker.pendingFactTotal();
        }
        return pending;
    }

    private StockMatchWorker workerFor(String stockCode) {
        return workers[Math.floorMod(stockCode.hashCode(), workers.length)];
    }
}
