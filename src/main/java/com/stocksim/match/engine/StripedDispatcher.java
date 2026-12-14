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
import com.stocksim.stock.event.StockStatusChangedEvent;
import io.micrometer.core.instrument.Gauge;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(prefix = "stocksim.match", name = "engine", havingValue = "striped", matchIfMissing = true)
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
    private final MatchTestHooks testHooks;
    private final StockMatchWorker[] workers;
    private final Set<String> activeStocks = ConcurrentHashMap.newKeySet();
    private volatile boolean running;
    private volatile boolean failStopped;
    private volatile boolean suspended;
    private volatile boolean stopping;
    private boolean stopped;

    public StripedDispatcher(MatchProperties properties, OrderRegistry registry,
                             TradeOrderMapper tradeOrderMapper, DealRecordMapper dealRecordMapper,
                             StockStatusReader stockStatusReader, DealJournal dealJournal,
                             BizNoGenerator bizNoGenerator, DealSeq dealSeq,
                             OrderCancelCore cancelCore, MatchStats stats, OpenOrderReader openOrderReader,
                             ObjectProvider<MatchTestHooks> testHooks) {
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
        this.testHooks = testHooks.getIfAvailable();
        this.workers = new StockMatchWorker[properties.getStripes()];
        for (int i = 0; i < workers.length; i++) {
            workers[i] = new StockMatchWorker(i, properties.getQueueCapacity(), registry, stockStatusReader,
                    dealJournal, bizNoGenerator, dealSeq, cancelCore, stats, openOrderReader, this.testHooks);
        }
        dealJournal.setAckSink(this::submitJournalAck);
        dealJournal.setHaltHandler(this::failStop);
        registerGauges();
    }

    private void registerGauges() {
        if (stats.registry() == null) {
            return;
        }
        for (StockMatchWorker worker : workers) {
            Gauge.builder("match.queue.depth", worker, StockMatchWorker::queueSize)
                    .tag("stripe", Integer.toString(worker.stripe())).register(stats.registry());
            Gauge.builder("match.queue.capacity", worker, ignored -> properties.getQueueCapacity())
                    .tag("stripe", Integer.toString(worker.stripe())).register(stats.registry());
            Gauge.builder("match.pending.fact.qty", worker, StockMatchWorker::pendingFactTotal)
                    .tag("stripe", Integer.toString(worker.stripe())).register(stats.registry());
        }
        Gauge.builder("match.journal.queue.depth", dealJournal, DealJournal::queueSize)
                .register(stats.registry());
        Gauge.builder("match.journal.pending.drafts", dealJournal, journal -> journal.pending())
                .register(stats.registry());
        Gauge.builder("match.deal.seq.lag", dealSeq, seq -> Math.max(0, seq.current() - seq.committed()))
                .register(stats.registry());
        Gauge.builder("match.running", this, dispatcher -> dispatcher.running ? 1 : 0).register(stats.registry());
        Gauge.builder("match.fail.stopped", this, dispatcher -> dispatcher.failStopped ? 1 : 0).register(stats.registry());
        Gauge.builder("match.suspended", this, dispatcher -> dispatcher.suspended ? 1 : 0).register(stats.registry());
    }

    @PostConstruct
    public synchronized void rebuild() {
        registry.clear();
        activeStocks.clear();
        for (StockMatchWorker worker : workers) {
            worker.clear();
        }
        Map<String, Integer> statuses = stockStatusReader.refresh();
        for (StockMatchWorker worker : workers) {
            worker.seedStatuses(statuses);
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

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onStockStatusChanged(StockStatusChangedEvent event) {
        applyStockStatus(event.stockCode(), event.status());
    }

    @Override
    public void calibrateStockStatuses() {
        stockStatusReader.refresh().forEach(this::applyStockStatus);
    }

    private void applyStockStatus(String stockCode, Integer status) {
        stockStatusReader.update(stockCode, status);
        offer(new MatchCommand.StatusCmd(stockCode, status, MDC.get("traceId")));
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
        if (!running || failStopped || stopping) {
            log.warn("撮合器未运行，命令留待 Sweeper, command={}", command.getClass().getSimpleName());
            return;
        }
        if (suspended && !(command instanceof MatchCommand.CancelCmd
                || command instanceof MatchCommand.ExpireCmd
                || command instanceof MatchCommand.StatusCmd)) {
            return;
        }
        if (testHooks != null && (command instanceof MatchCommand.NewOrderCmd
                || command instanceof MatchCommand.SweepOrderCmd) && testHooks.skipDispatch()) {
            log.warn("[test-mode] 派发窗口跳过 offer，命令留待 Sweeper, command={}",
                    command.getClass().getSimpleName());
            return;
        }
        StockMatchWorker worker = command.stockCode() == null ? null : workerFor(command.stockCode());
        if (worker != null && !worker.submit(command)) {
            stats.matchQueueOfferFailed();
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
        if (failStopped) {
            throw new IllegalStateException("撮合器处于 fail-stop，不能执行日切屏障");
        }
        if (suspended) {
            return;
        }
        if (!running) {
            throw new IllegalStateException("撮合器未运行，不能执行日切屏障");
        }
        suspended = true;
        try {
            awaitWorkerBarriers();
            if (!dealJournal.awaitIdle(3_000)) {
                throw new IllegalStateException("DealJournal 3 秒内未排空，取消日切");
            }
            awaitWorkerBarriers();
            log.info("striped 日切屏障完成: 撮合已暂停，Journal 与 stripe 在途命令已排空");
        } catch (RuntimeException e) {
            suspended = false;
            throw e;
        }
    }

    @Override
    public synchronized void resume() {
        if (failStopped) {
            resumeFromHalt();
            return;
        }
        if (!suspended) {
            start();
            return;
        }
        suspended = false;
        start();
        for (String stockCode : activeStocks) {
            tick(stockCode);
        }
        log.info("striped 日切屏障解除: 恢复撮合, 股票 {} 只", activeStocks.size());
    }

    private void awaitWorkerBarriers() {
        List<CompletableFuture<Void>> barriers = new ArrayList<>(workers.length);
        for (StockMatchWorker worker : workers) {
            CompletableFuture<Void> barrier = new CompletableFuture<>();
            barriers.add(barrier);
            if (!worker.submit(new MatchCommand.BarrierCmd(MDC.get("traceId"), barrier))) {
                barrier.completeExceptionally(new IllegalStateException("stripe 队列已满，无法建立日切屏障"));
            }
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        for (CompletableFuture<Void> barrier : barriers) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new IllegalStateException("stripe 2 秒内未排空，取消日切");
            }
            try {
                barrier.get(remaining, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("日切屏障等待被中断", e);
            } catch (Exception e) {
                throw new IllegalStateException("stripe 日切屏障失败", e);
            }
        }
    }

    private void resumeFromHalt() {
        if (running) {
            return;
        }
        if (!stopWorkers()) {
            throw new IllegalStateException("stripe worker 尚未退出，不能恢复撮合");
        }
        dealJournal.resumeFromHalt();
        rebuild();
        failStopped = false;
        suspended = false;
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

    public Map<String, Object> statsSnapshot() {
        List<Map<String, Object>> stripes = new ArrayList<>(workers.length);
        for (StockMatchWorker worker : workers) {
            Map<String, Object> stripe = new LinkedHashMap<>();
            stripe.put("stripe", worker.stripe());
            stripe.put("queueDepth", worker.queueSize());
            stripe.put("queueCapacity", properties.getQueueCapacity());
            stripe.put("outstanding", worker.outstanding());
            stripe.put("pendingFactQty", worker.pendingFactTotal());
            stripes.add(stripe);
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("running", running);
        snapshot.put("failStopped", failStopped);
        snapshot.put("suspended", suspended);
        snapshot.put("activeStocks", activeStocks.size());
        snapshot.put("stripes", stripes);
        snapshot.put("journalPending", dealJournal.pending());
        snapshot.put("journalQueueCapacity", properties.getJournal().getQueueCapacity());
        snapshot.put("dealSeqCurrent", dealSeq.current());
        snapshot.put("dealSeqCommitted", dealSeq.committed());
        snapshot.put("dealSeqLag", Math.max(0, dealSeq.current() - dealSeq.committed()));
        snapshot.put("pendingFactQty", pendingFactQty());
        return snapshot;
    }

    @Override
    public synchronized void start() {
        if (running || failStopped || workersAlive()) {
            return;
        }
        if (stopped) {
            dealJournal.stop();
            if (dealJournal.isAlive() || !stopWorkers()) {
                throw new IllegalStateException("撮合线程尚未退出，不能重启");
            }
            rebuild();
            stopped = false;
        }
        if (!dealJournal.start()) {
            return;
        }
        stopping = false;
        running = true;
        for (StockMatchWorker worker : workers) {
            worker.start();
        }
    }

    @Override
    public synchronized void stop() {
        if (stopping) {
            return;
        }
        if (!running) {
            return;
        }
        stopping = true;
        running = false;
        stopped = true;
        log.info("striped 优雅停机开始: 拒收新命令，排空 worker 在途命令");
        if (!awaitWorkerCommands(2_000)) {
            log.warn("striped worker 2 秒内未排空命令，继续尽力停机: stripePending={}", pendingWorkerCommands());
        }
        log.info("striped worker 首轮排空完成: journalPending={}, stripePending={}",
                dealJournal.pending(), pendingWorkerCommands());
        dealJournal.stop();
        if (!awaitWorkerIdle(2_000)) {
            log.warn("striped worker 2 秒内未处理最终 Ack: journalPending={}, stripePending={}, pendingFactQty={}",
                    dealJournal.pending(), pendingWorkerCommands(), pendingFactQty());
        } else {
            log.info("striped worker 最终 Ack 排空完成: journalPending={}, stripePending={}, pendingFactQty={}",
                    dealJournal.pending(), pendingWorkerCommands(), pendingFactQty());
        }
        boolean workersStopped = stopWorkers();
        log.info("striped 优雅停机结束: journalPending={}, stripePending={}, pendingFactQty={}, workersStopped={}",
                dealJournal.pending(), pendingWorkerCommands(), pendingFactQty(), workersStopped);
        stopping = false;
    }

    private long pendingWorkerCommands() {
        long pending = 0;
        for (StockMatchWorker worker : workers) {
            pending += worker.outstanding();
        }
        return pending;
    }

    private long pendingFactQty() {
        long pending = 0;
        for (StockMatchWorker worker : workers) {
            pending += worker.pendingFactTotal();
        }
        return pending;
    }

    private boolean awaitWorkerCommands(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        for (StockMatchWorker worker : workers) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0 || !worker.awaitCommands(TimeUnit.NANOSECONDS.toMillis(remaining))) {
                return false;
            }
        }
        return true;
    }

    private boolean awaitWorkerIdle(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        for (StockMatchWorker worker : workers) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0 || !worker.awaitIdle(TimeUnit.NANOSECONDS.toMillis(remaining))) {
                return false;
            }
        }
        return true;
    }

    private boolean stopWorkers() {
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
        return !workersAlive() && pendingWorkerCommands() == 0;
    }

    private boolean workersAlive() {
        for (StockMatchWorker worker : workers) {
            if (worker.isAlive()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    boolean isFailStopped() {
        return failStopped;
    }

    boolean isSuspended() {
        return suspended;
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
