package com.stocksim.match.notify;

import com.stocksim.match.engine.DealContext;
import com.stocksim.match.service.DealBookingService;
import com.stocksim.match.service.DealBookingTaskService;
import com.stocksim.match.service.DealFactService;
import com.stocksim.mq.DealBookingFailureHandler;
import com.stocksim.order.entity.TradeOrder;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * 同步回报（notify=sync）：一笔成交一个本地事务（T2），成交事实落库 + 买卖双方记账 + 日汇总 + 行情量额。
 * 成交事实复用 DealFactService、单侧记账复用 DealBookingService（与异步口径只有一份）；
 * 重放/重试被 uk_deal_no / uk_flow_no 拦截整体回滚（R1§6.5、R3）。
 */
@Component
@ConditionalOnProperty(prefix = "stocksim.deal", name = "notify", havingValue = "sync")
public class SyncDealNotify implements DealNotify {

    private final DealBookingService bookingService;
    private final DealFactService dealFactService;
    private final DealBookingFailureHandler failureHandler;
    private final DealBookingTaskService bookingTaskService;
    private final TransactionOperations transactionOperations;

    public SyncDealNotify(DealBookingService bookingService, DealFactService dealFactService,
                          DealBookingFailureHandler failureHandler, DealBookingTaskService bookingTaskService,
                          @Qualifier("syncBookingTransactionTemplate") TransactionOperations transactionOperations) {
        this.bookingService = bookingService;
        this.dealFactService = dealFactService;
        this.failureHandler = failureHandler;
        this.bookingTaskService = bookingTaskService;
        this.transactionOperations = transactionOperations;
    }

    @Override
    @Transactional
    public void onDeal(DealContext ctx) {
        dealFactService.recordDealFact(ctx);
        try {
            transactionOperations.executeWithoutResult(status -> {
                TradeOrder buy = bookingService.requireOpenOrder(ctx.buyerOrderNo(), ctx.buyerUserId());
                bookingService.bookBuy(ctx, buy);
            });
        } catch (RuntimeException e) {
            if (!isBookedDuplicate(ctx, true, e)) {
                if (handleDeterministicFailure(ctx, true, e)) {
                    return;
                }
                throw e;
            }
        }
        try {
            transactionOperations.executeWithoutResult(status -> {
                TradeOrder sell = bookingService.requireOpenOrder(ctx.sellerOrderNo(), ctx.sellerUserId());
                bookingService.bookSell(ctx, sell);
            });
        } catch (RuntimeException e) {
            if (!isBookedDuplicate(ctx, false, e)) {
                if (handleDeterministicFailure(ctx, false, e)) {
                    return;
                }
                throw e;
            }
        }
    }

    private boolean isBookedDuplicate(DealContext ctx, boolean buy, RuntimeException e) {
        return DealBookingTaskService.isDeterministicFailure(e) && bookingTaskService.isBooked(ctx.dealNo(), buy);
    }

    private boolean handleDeterministicFailure(DealContext ctx, boolean buy, RuntimeException e) {
        if (!DealBookingTaskService.isDeterministicFailure(e)
                || !failureHandler.handleInCurrentTransaction(ctx.dealNo(), buy, e)) {
            return false;
        }
        if (bookingTaskService.isBooked(ctx.dealNo(), !buy)) {
            return true;
        }
        return bookingTaskService.markFailedInCurrentTransaction(ctx.dealNo(), !buy,
                "对侧确定性记账失败，同步交易停止双侧记账转人工");
    }
}
