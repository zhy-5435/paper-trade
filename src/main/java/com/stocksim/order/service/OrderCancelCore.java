package com.stocksim.order.service;

import com.stocksim.account.service.AccountService;
import com.stocksim.common.BizException;
import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.ErrorCode;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.util.OrderStateMachine;
import com.stocksim.position.service.PositionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;

@Service
public class OrderCancelCore {

    private static final Logger log = LoggerFactory.getLogger(OrderCancelCore.class);
    private static final int MAX_CAS_RETRY = 3;
    private static final int DIRECTION_BUY = 1;
    private static final int CHANGE_USER_CANCEL = 2;
    private static final int CHANGE_EXPIRE = 3;

    private final TradeOrderMapper tradeOrderMapper;
    private final DealRecordMapper dealRecordMapper;
    private final AccountService accountService;
    private final PositionService positionService;
    private final OrderService orderService;
    private final TransactionTemplate transactionTemplate;

    public OrderCancelCore(TradeOrderMapper tradeOrderMapper, DealRecordMapper dealRecordMapper,
                           AccountService accountService, PositionService positionService,
                           OrderService orderService, TransactionTemplate transactionTemplate) {
        this.tradeOrderMapper = tradeOrderMapper;
        this.dealRecordMapper = dealRecordMapper;
        this.accountService = accountService;
        this.positionService = positionService;
        this.orderService = orderService;
        this.transactionTemplate = transactionTemplate;
    }

    public OrderResponse cancel(Long userId, String orderNo) {
        for (int attempt = 0; attempt < MAX_CAS_RETRY; attempt++) {
            try {
                Boolean done = transactionTemplate.execute(status -> {
                    TradeOrder cur = tradeOrderMapper.selectByOrderNoForUpdate(orderNo);
                    if (cur == null || !isOpen(cur)) {
                        throw new BizException(ErrorCode.CANCEL_NOT_ALLOWED, "当前状态不允许撤单");
                    }
                    assertNoInFlight(cur);
                    int toStatus = cur.getStatus() == OrderStateMachine.PENDING
                            ? OrderStateMachine.CANCELED : OrderStateMachine.PARTIAL_CANCELED;
                    TradeOrder update = unfreezeAndBuildUpdate(cur, "用户撤单");
                    if (!orderService.casTransit(cur, toStatus, update, CHANGE_USER_CANCEL, userId)) {
                        throw new BizException(ErrorCode.SYSTEM_BUSY, "订单CAS冲突，待重试");
                    }
                    return true;
                });
                if (Boolean.TRUE.equals(done)) {
                    return orderService.getOrder(userId, orderNo);
                }
            } catch (BizException e) {
                if (e.getErrorCode() == ErrorCode.SYSTEM_BUSY) {
                    continue;
                }
                throw e;
            }
        }
        throw new BizException(ErrorCode.SYSTEM_BUSY, "撤单并发冲突: " + orderNo);
    }

    public boolean expire(String orderNo) {
        for (int attempt = 0; attempt < MAX_CAS_RETRY; attempt++) {
            try {
                Integer result = transactionTemplate.execute(status -> {
                    TradeOrder cur = tradeOrderMapper.selectByOrderNoForUpdate(orderNo);
                    if (cur == null || !isOpen(cur)) {
                        return 0;
                    }
                    if (dealRecordMapper.sumDealQtyByOrderNo(orderNo) != cur.getMatchedQty()) {
                        return -1;
                    }
                    TradeOrder update = unfreezeAndBuildUpdate(cur, "日切过期撤单");
                    if (!orderService.casTransit(cur, OrderStateMachine.EXPIRED, update, CHANGE_EXPIRE, null)) {
                        throw new BizException(ErrorCode.SYSTEM_BUSY, "订单CAS冲突，待重试");
                    }
                    return 1;
                });
                if (result != null && result == -1) {
                    log.warn("过期撤单遇在途记账, 跳过待重跑, orderNo={}", orderNo);
                }
                return result != null && result == 1;
            } catch (BizException e) {
                if (e.getErrorCode() == ErrorCode.SYSTEM_BUSY) {
                    continue;
                }
                throw e;
            }
        }
        throw new BizException(ErrorCode.SYSTEM_BUSY, "日切撤单并发冲突: " + orderNo);
    }

    private void assertNoInFlight(TradeOrder order) {
        long recorded = dealRecordMapper.sumDealQtyByOrderNo(order.getOrderNo());
        if (recorded != order.getMatchedQty()) {
            throw new BizException(ErrorCode.MATCH_CONFLICT, "存在在途记账，请稍后重试撤单");
        }
    }

    private TradeOrder unfreezeAndBuildUpdate(TradeOrder order, String rejectReason) {
        if (order.getDirection() == DIRECTION_BUY) {
            if (order.getFrozenAmount().signum() > 0) {
                accountService.unfreeze(order.getUserId(), order.getFrozenAmount(),
                        BizNoGenerator.cancelFund(order.getOrderNo()), order.getOrderNo());
            }
        } else if (order.getFrozenQty() > 0) {
            positionService.unfreeze(order.getUserId(), order.getStockCode(), order.getFrozenQty(),
                    BizNoGenerator.cancelPosition(order.getOrderNo()), order.getOrderNo());
        }
        TradeOrder update = new TradeOrder();
        update.setRejectReason(rejectReason);
        update.setFrozenAmount(BigDecimal.ZERO);
        update.setFrozenQty(0L);
        return update;
    }

    private static boolean isOpen(TradeOrder order) {
        return order.getStatus() == OrderStateMachine.PENDING
                || order.getStatus() == OrderStateMachine.PARTIAL_FILLED;
    }
}
