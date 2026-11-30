package com.stocksim.match.service;

import com.stocksim.account.entity.FundFlow;
import com.stocksim.account.mapper.UserAccountMapper;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.mq.DealBookingFailureHandler;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.position.entity.PositionFlow;
import com.stocksim.position.mapper.UserPositionMapper;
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
 * 非确定性异常整体回滚交 MQ 重试。本侧流水已存在或任务已记账/待人工则跳过该侧。
 */
@Service
@ConditionalOnProperty(prefix = "stocksim.match", name = "engine", havingValue = "striped")
public class DealBookingMergedService {

    private static final Logger log = LoggerFactory.getLogger(DealBookingMergedService.class);

    private final DealBookingService bookingService;
    private final DealBookingTaskService taskService;
    private final DealBookingFailureHandler failureHandler;
    private final TradeOrderMapper tradeOrderMapper;
    private final UserAccountMapper userAccountMapper;
    private final UserPositionMapper userPositionMapper;
    private final TransactionOperations mergedTransaction;
    private final TransactionOperations sideTransaction;

    public DealBookingMergedService(DealBookingService bookingService, DealBookingTaskService taskService,
                                    DealBookingFailureHandler failureHandler, TradeOrderMapper tradeOrderMapper,
                                    UserAccountMapper userAccountMapper, UserPositionMapper userPositionMapper,
                                    @Qualifier("dealBookingMergedTransactionTemplate")
                                    TransactionOperations mergedTransaction,
                                    @Qualifier("dealBookingSideTransactionTemplate")
                                    TransactionOperations sideTransaction) {
        this.bookingService = bookingService;
        this.taskService = taskService;
        this.failureHandler = failureHandler;
        this.tradeOrderMapper = tradeOrderMapper;
        this.userAccountMapper = userAccountMapper;
        this.userPositionMapper = userPositionMapper;
        this.mergedTransaction = mergedTransaction;
        this.sideTransaction = sideTransaction;
    }

    public void bookBoth(DealContext ctx) {
        SideState buy = state(ctx.dealNo(), true);
        SideState sell = state(ctx.dealNo(), false);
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
        preLock(ctx.stockCode(), pending);
        if (buyPending) {
            bookSide(ctx, true);
        }
        if (sellPending) {
            bookSide(ctx, false);
        }
    }

    private void preLock(String stockCode, List<Side> pending) {
        List<Side> orderLockOrder = pending.stream()
                .sorted(Comparator.comparing(Side::userId).thenComparing(Side::orderNo))
                .toList();
        for (Side side : orderLockOrder) {
            tradeOrderMapper.selectByOrderNoAndUserIdForUpdate(side.orderNo(), side.userId());
        }
        List<Long> userIds = pending.stream().map(Side::userId).distinct().sorted().toList();
        for (Long userId : userIds) {
            userAccountMapper.selectByUserIdForUpdate(userId);
        }
        for (Long userId : userIds) {
            userPositionMapper.selectByUserStockForUpdate(userId, stockCode);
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
            if (!failureHandler.handleInCurrentTransaction(ctx.dealNo(), buy, e)) {
                throw e;
            }
            log.warn("合并记账单侧确定性失败已转人工, dealNo={}, side={}", ctx.dealNo(), buy ? "BUY" : "SELL");
        }
    }

    private SideState state(String dealNo, boolean buy) {
        if (bookingService.alreadyBooked(dealNo, buy)) {
            return SideState.DONE;
        }
        DealBookingTask task = taskService.find(dealNo, buy);
        if (task == null) {
            return SideState.PENDING;
        }
        if (task.getStatus() == DealBookingTask.STATUS_BOOKED) {
            return SideState.DONE;
        }
        if (task.getStatus() == DealBookingTask.STATUS_FAILED) {
            return SideState.FAILED;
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
