package com.stocksim.match.service;

import com.stocksim.account.entity.FundFlow;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.mq.DealBookingFailureHandler;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.position.entity.PositionFlow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * N2 striped 合并记账：一条统一成交消息在一个外层事务内完成买卖双侧记账。
 * 加锁顺序固定为订单(userId, orderNo) → 账户(userId) → 持仓(userId, stockCode)，全部按 userId 升序，
 * 避免交叉用户并发成交的锁逆序死锁；每侧用 NESTED 保存点隔离，确定性失败只回滚该侧并置待人工，
 * 非确定性异常整体回滚交 MQ 重试。任务已记账/待人工则跳过该侧，一次查询取回双侧任务。
 */
@Service
@ConditionalOnProperty(prefix = "stocksim.match", name = "engine", havingValue = "striped", matchIfMissing = true)
public class DealBookingMergedService {

    private static final Logger log = LoggerFactory.getLogger(DealBookingMergedService.class);

    private final DealBookingService bookingService;
    private final DealBookingTaskService taskService;
    private final DealBookingFailureHandler failureHandler;
    private final TransactionOperations mergedTransaction;
    private final TransactionOperations sideTransaction;

    public DealBookingMergedService(DealBookingService bookingService, DealBookingTaskService taskService,
                                    DealBookingFailureHandler failureHandler,
                                    @Qualifier("dealBookingMergedTransactionTemplate")
                                    TransactionOperations mergedTransaction,
                                    @Qualifier("dealBookingSideTransactionTemplate")
                                    TransactionOperations sideTransaction) {
        this.bookingService = bookingService;
        this.taskService = taskService;
        this.failureHandler = failureHandler;
        this.mergedTransaction = mergedTransaction;
        this.sideTransaction = sideTransaction;
    }

    public void bookBoth(DealContext ctx) {
        List<DealBookingTask> tasks = taskService.findBoth(ctx.dealNo());
        SideState buy = stateOf(tasks, true);
        SideState sell = stateOf(tasks, false);
        if (!buy.pending() && !sell.pending()) {
            return;
        }
        try {
            mergedTransaction.executeWithoutResult(status -> bookInTransaction(ctx, buy.pending(), sell.pending()));
        } catch (RuntimeException e) {
            if (!DealBookingTaskService.isDeterministicFailure(e)) {
                throw e;
            }
            // 保存点外（预锁等）出现的确定性失败：两侧待记账转人工，避免无意义重试
            if (buy.pending()) {
                failureHandler.handle(ctx.dealNo(), true, e);
            }
            if (sell.pending()) {
                failureHandler.handle(ctx.dealNo(), false, e);
            }
        }
    }

    private void bookInTransaction(DealContext ctx, boolean buyPending, boolean sellPending) {
        List<Side> pending = new ArrayList<>(2);
        if (buyPending) {
            pending.add(new Side(true, ctx.buyerUserId(), ctx.buyerOrderNo()));
        }
        if (sellPending) {
            pending.add(new Side(false, ctx.sellerUserId(), ctx.sellerOrderNo()));
        }
        // 直接按 userId 升序逐侧加锁（订单 → 账户 → 持仓），省去预锁 SELECT 且保持全局锁序一致
        pending.sort(Comparator.comparing(Side::userId).thenComparing(Side::orderNo));
        for (Side side : pending) {
            bookSide(ctx, side.buy());
        }
    }

    private void bookSide(DealContext ctx, boolean buy) {
        try {
            sideTransaction.executeWithoutResult(status -> {
                TradeOrder order = buy
                        ? bookingService.requireOpenOrder(ctx.buyerOrderNo(), ctx.buyerUserId())
                        : bookingService.requireOpenOrder(ctx.sellerOrderNo(), ctx.sellerUserId());
                List<FundFlow> fundFlows = new ArrayList<>(2);
                List<PositionFlow> positionFlows = new ArrayList<>(1);
                if (buy) {
                    bookingService.bookBuy(ctx, order, fundFlows, positionFlows);
                } else {
                    bookingService.bookSell(ctx, order, fundFlows, positionFlows);
                }
                bookingService.insertFlows(fundFlows, positionFlows);
                taskService.markBooked(ctx.dealNo(), buy);
            });
        } catch (RuntimeException e) {
            if (DealBookingTaskService.isDeterministicFailure(e)
                    && bookingService.alreadyBookedNow(ctx.dealNo(), buy)) {
                // 并发重复投递：本侧流水已由另一事务提交，失败只是重复记账，补置任务已记账
                taskService.markBooked(ctx.dealNo(), buy);
                log.debug("合并记账单侧重复投递，流水已存在按已记账处理, dealNo={}, side={}",
                        ctx.dealNo(), buy ? "BUY" : "SELL");
                return;
            }
            if (!failureHandler.handleInCurrentTransaction(ctx.dealNo(), buy, e)) {
                throw e;
            }
            log.warn("合并记账单侧确定性失败已转人工, dealNo={}, side={}", ctx.dealNo(), buy ? "BUY" : "SELL");
        }
    }

    /** 任务状态与账务流水同事务提交，任务状态即本侧终态；任务缺失按待记账处理 */
    private static SideState stateOf(List<DealBookingTask> tasks, boolean buy) {
        int side = buy ? DealBookingTask.SIDE_BUY : DealBookingTask.SIDE_SELL;
        for (DealBookingTask task : tasks) {
            if (task.getSide() == side) {
                if (task.getStatus() == DealBookingTask.STATUS_BOOKED) {
                    return SideState.DONE;
                }
                if (task.getStatus() == DealBookingTask.STATUS_FAILED) {
                    return SideState.FAILED;
                }
                return SideState.PENDING;
            }
        }
        return SideState.PENDING;
    }

    private record Side(boolean buy, Long userId, String orderNo) {
    }

    private enum SideState {
        PENDING(true), DONE(false), FAILED(false);

        private final boolean pending;

        SideState(boolean pending) {
            this.pending = pending;
        }

        private boolean pending() {
            return pending;
        }
    }
}
