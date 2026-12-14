package com.stocksim.match.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.stocksim.account.entity.FundFlow;
import com.stocksim.account.mapper.FundFlowMapper;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.engine.MatchStats;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.match.entity.DealOrderDaily;
import com.stocksim.match.mapper.DealOrderDailyMapper;
import com.stocksim.mq.DealBookingFailureHandler;
import com.stocksim.order.entity.OrderStatusLog;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.OrderStatusLogMapper;
import com.stocksim.position.entity.PositionFlow;
import com.stocksim.position.mapper.PositionFlowMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 批次 B 微批记账：一个股票 lane 的一批成交共用一个外层事务。
 * 侧级按 (userId, orderNo, dealSeq, side) 全局排序加锁，同订单严格 dealSeq 递增；
 * 每侧 NESTED 保存点 + 本地 sink，确定性失败只回滚该侧并置任务 3，其余侧继续；
 * 成功侧的资金/持仓流水、状态日志、日汇总与任务置 2 全部在提交前一次性多值落库，整批只 COMMIT 一次。
 * 非确定性异常使整批回滚，任务保持 1，由执行器退避重试或补偿恢复。
 */
@Service
@ConditionalOnProperty(prefix = "stocksim.match", name = "engine", havingValue = "striped", matchIfMissing = true)
public class DealBookingBatchService {

    private static final Logger log = LoggerFactory.getLogger(DealBookingBatchService.class);

    private final DealBookingService bookingService;
    private final DealBookingTaskService taskService;
    private final DealBookingFailureHandler failureHandler;
    private final FundFlowMapper fundFlowMapper;
    private final PositionFlowMapper positionFlowMapper;
    private final OrderStatusLogMapper orderStatusLogMapper;
    private final DealOrderDailyMapper dealOrderDailyMapper;
    private final TransactionOperations batchTransaction;
    private final TransactionOperations sideTransaction;
    private final MatchStats stats;

    public DealBookingBatchService(DealBookingService bookingService, DealBookingTaskService taskService,
                                   DealBookingFailureHandler failureHandler, FundFlowMapper fundFlowMapper,
                                   PositionFlowMapper positionFlowMapper, OrderStatusLogMapper orderStatusLogMapper,
                                   DealOrderDailyMapper dealOrderDailyMapper,
                                   @Qualifier("dealBookingBatchTransactionTemplate")
                                   TransactionOperations batchTransaction,
                                   @Qualifier("dealBookingSideTransactionTemplate")
                                   TransactionOperations sideTransaction, MatchStats stats) {
        this.bookingService = bookingService;
        this.taskService = taskService;
        this.failureHandler = failureHandler;
        this.fundFlowMapper = fundFlowMapper;
        this.positionFlowMapper = positionFlowMapper;
        this.orderStatusLogMapper = orderStatusLogMapper;
        this.dealOrderDailyMapper = dealOrderDailyMapper;
        this.batchTransaction = batchTransaction;
        this.sideTransaction = sideTransaction;
        this.stats = stats;
    }

    /**
     * 记账一个微批。调用方负责重试与丢弃语义；本方法要么整批提交，要么整体回滚抛出。
     */
    public void bookBatch(List<DealContext> deals) {
        List<DealBookingTask> tasks = taskService.findByDealNos(deals.stream().map(DealContext::dealNo).toList());
        Map<String, List<DealBookingTask>> tasksByDeal = new HashMap<>();
        for (DealBookingTask task : tasks) {
            tasksByDeal.computeIfAbsent(task.getDealNo(), k -> new ArrayList<>(2)).add(task);
        }

        List<SideUnit> units = new ArrayList<>();
        int skipped = 0;
        for (DealContext ctx : deals) {
            List<DealBookingTask> dealTasks = tasksByDeal.getOrDefault(ctx.dealNo(), List.of());
            if (pending(dealTasks, true)) {
                units.add(new SideUnit(ctx, true, ctx.buyerUserId(), ctx.buyerOrderNo()));
            } else {
                skipped++;
            }
            if (pending(dealTasks, false)) {
                units.add(new SideUnit(ctx, false, ctx.sellerUserId(), ctx.sellerOrderNo()));
            } else {
                skipped++;
            }
        }
        // 同订单严格按 dealSeq 递增，买卖侧以 side 兜底；全局按用户/订单排序保持既有锁序
        units.sort(Comparator.comparing(SideUnit::userId)
                .thenComparing(SideUnit::orderNo)
                .thenComparingLong(unit -> unit.ctx().dealSeq())
                .thenComparing(SideUnit::buy));
        if (units.isEmpty()) {
            recordSkipped(skipped);
            return;
        }

        List<FundFlow> fundFlows = new ArrayList<>();
        List<PositionFlow> positionFlows = new ArrayList<>();
        List<OrderStatusLog> statusLogs = new ArrayList<>();
        List<DealOrderDaily> dailyDeltas = new ArrayList<>();
        List<DealBookingTask> booked = new ArrayList<>(units.size());
        List<SideUnit> bookSucceeded = new ArrayList<>(units.size());
        List<SideUnit> deterministicFailed = new ArrayList<>();

        AtomicLong commitStart = new AtomicLong();
        batchTransaction.executeWithoutResult(status -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    commitStart.set(System.nanoTime());
                }

                @Override
                public void afterCommit() {
                    long start = commitStart.get();
                    if (start > 0) {
                        stats.recordBatchCommit(System.nanoTime() - start);
                    }
                }
            });
            for (SideUnit unit : units) {
                try {
                    bookSide(unit, fundFlows, positionFlows, statusLogs, dailyDeltas, booked, bookSucceeded);
                } catch (RuntimeException e) {
                    if (DealBookingTaskService.isDeterministicFailure(e)
                            && bookingService.alreadyBookedNow(unit.ctx().dealNo(), unit.buy())) {
                        // 并发重复投递：本侧流水已由另一事务提交，失败只是重复记账，补置任务已记账
                        booked.add(taskOf(unit));
                        bookSucceeded.add(unit);
                        continue;
                    }
                    if (!failureHandler.handleInCurrentTransaction(unit.ctx().dealNo(), unit.buy(), e)) {
                        throw e;
                    }
                    deterministicFailed.add(unit);
                }
            }
            if (!fundFlows.isEmpty()) {
                fundFlowMapper.insertBatch(fundFlows);
            }
            if (!positionFlows.isEmpty()) {
                positionFlowMapper.insertBatch(positionFlows);
            }
            if (!statusLogs.isEmpty()) {
                orderStatusLogMapper.insertBatch(statusLogs);
            }
            if (!dailyDeltas.isEmpty()) {
                dealOrderDailyMapper.accumulateBatch(aggregateDaily(dailyDeltas));
            }
            if (!booked.isEmpty()) {
                taskService.markBookedBatch(booked);
            }
        });

        for (SideUnit unit : bookSucceeded) {
            stats.bookingSide("success");
            stats.recordBookingCommitted(unit.ctx().dealNo(), unit.buy() ? 1 : 2);
        }
        for (SideUnit unit : deterministicFailed) {
            stats.bookingSide("failed");
            log.warn("微批记账单侧确定性失败已转人工, dealNo={}, side={}",
                    unit.ctx().dealNo(), unit.buy() ? "BUY" : "SELL");
        }
        recordSkipped(skipped);
        if (skipped > 0 || !deterministicFailed.isEmpty()) {
            log.debug("微批记账完成: 处理 {} 侧, 跳过 {} 侧, 转人工 {} 侧",
                    bookSucceeded.size(), skipped, deterministicFailed.size());
        }
    }

    /** 单侧在保存点内记账：sink 先落本地，成功后才合并进批次总 sink */
    private void bookSide(SideUnit unit, List<FundFlow> fundFlows, List<PositionFlow> positionFlows,
                          List<OrderStatusLog> statusLogs, List<DealOrderDaily> dailyDeltas,
                          List<DealBookingTask> booked, List<SideUnit> bookSucceeded) {
        List<FundFlow> sideFundFlows = new ArrayList<>(2);
        List<PositionFlow> sidePositionFlows = new ArrayList<>(1);
        List<OrderStatusLog> sideStatusLogs = new ArrayList<>(1);
        List<DealOrderDaily> sideDailyDeltas = new ArrayList<>(1);
        sideTransaction.executeWithoutResult(status -> {
            TradeOrder order = unit.buy()
                    ? bookingService.requireOpenOrder(unit.ctx().buyerOrderNo(), unit.ctx().buyerUserId())
                    : bookingService.requireOpenOrder(unit.ctx().sellerOrderNo(), unit.ctx().sellerUserId());
            if (unit.buy()) {
                bookingService.bookBuy(unit.ctx(), order, sideFundFlows, sidePositionFlows,
                        sideStatusLogs, sideDailyDeltas);
            } else {
                bookingService.bookSell(unit.ctx(), order, sideFundFlows, sidePositionFlows,
                        sideStatusLogs, sideDailyDeltas);
            }
        });
        fundFlows.addAll(sideFundFlows);
        positionFlows.addAll(sidePositionFlows);
        statusLogs.addAll(sideStatusLogs);
        dailyDeltas.addAll(sideDailyDeltas);
        booked.add(taskOf(unit));
        bookSucceeded.add(unit);
    }

    private static DealBookingTask taskOf(SideUnit unit) {
        DealBookingTask task = new DealBookingTask();
        task.setDealNo(unit.ctx().dealNo());
        task.setSide(unit.buy() ? DealBookingTask.SIDE_BUY : DealBookingTask.SIDE_SELL);
        return task;
    }

    private static boolean pending(List<DealBookingTask> tasks, boolean buy) {
        int side = buy ? DealBookingTask.SIDE_BUY : DealBookingTask.SIDE_SELL;
        for (DealBookingTask task : tasks) {
            if (task.getSide() == side) {
                return task.getStatus() == DealBookingTask.STATUS_PENDING;
            }
        }
        return true;
    }

    private void recordSkipped(int skipped) {
        for (int i = 0; i < skipped; i++) {
            stats.bookingSide("skipped");
        }
    }

    /** 按 (order_no,user_id,trade_date) 聚合后一次多值 UPSERT，避免逐笔累加 */
    private static List<DealOrderDaily> aggregateDaily(List<DealOrderDaily> deltas) {
        Map<DailyKey, DealOrderDaily> aggregated = new LinkedHashMap<>();
        for (DealOrderDaily delta : deltas) {
            DailyKey key = new DailyKey(delta.getOrderNo(), delta.getUserId(), delta.getTradeDate());
            DealOrderDaily daily = aggregated.get(key);
            if (daily == null) {
                daily = new DealOrderDaily();
                daily.setId(IdWorker.getId());
                daily.setOrderNo(delta.getOrderNo());
                daily.setUserId(delta.getUserId());
                daily.setTradeDate(delta.getTradeDate());
                daily.setDealQty(0L);
                daily.setDealAmount(BigDecimal.ZERO);
                daily.setFeeAmount(BigDecimal.ZERO);
                aggregated.put(key, daily);
            }
            daily.setDealQty(daily.getDealQty() + (delta.getDealQty() == null ? 0L : delta.getDealQty()));
            daily.setDealAmount(daily.getDealAmount().add(delta.getDealAmount()));
            daily.setFeeAmount(daily.getFeeAmount().add(delta.getFeeAmount()));
        }
        return new ArrayList<>(aggregated.values());
    }

    private record SideUnit(DealContext ctx, boolean buy, Long userId, String orderNo) {
    }

    private record DailyKey(String orderNo, Long userId, LocalDate tradeDate) {
    }
}
