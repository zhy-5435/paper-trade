package com.stocksim.order.service.impl;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.stocksim.common.BookingInvariantException;
import com.stocksim.order.entity.OrderStatusLog;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.OrderStatusLogMapper;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.util.OrderStateMachine;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;

@Service
public class OrderLifecycleService {

    private final TradeOrderMapper tradeOrderMapper;
    private final OrderStatusLogMapper orderStatusLogMapper;

    public OrderLifecycleService(TradeOrderMapper tradeOrderMapper, OrderStatusLogMapper orderStatusLogMapper) {
        this.tradeOrderMapper = tradeOrderMapper;
        this.orderStatusLogMapper = orderStatusLogMapper;
    }

    public boolean casTransit(TradeOrder current, int toStatus, TradeOrder update, int changeType, Long operatorId) {
        // 多笔部分成交保持 PARTIAL_FILLED，但成交数量仍需通过版本 CAS 推进。
        if (current.getStatus() != toStatus) {
            OrderStateMachine.assertTransit(current.getStatus(), toStatus);
        }
        update.setId(current.getId());
        update.setVersion(current.getVersion());
        update.setStatus(toStatus);
        boolean ok = tradeOrderMapper.updateById(update) > 0;
        if (ok) {
            OrderStatusLog statusLog = new OrderStatusLog();
            statusLog.setOrderNo(current.getOrderNo());
            statusLog.setFromStatus(current.getStatus());
            statusLog.setToStatus(toStatus);
            statusLog.setChangeType(changeType);
            statusLog.setOperatorId(operatorId);
            orderStatusLogMapper.insert(statusLog);
        }
        return ok;
    }

    public TradeOrder bookTransit(TradeOrder current, long qty, BigDecimal amount, BigDecimal fee,
                                  BigDecimal unfreeze, boolean buy) {
        return bookTransit(current, qty, amount, fee, unfreeze, buy, null);
    }

    public TradeOrder bookTransit(TradeOrder current, long qty, BigDecimal amount, BigDecimal fee,
                                  BigDecimal unfreeze, boolean buy, List<OrderStatusLog> statusLogSink) {
        int updated = buy
                ? tradeOrderMapper.bookBuy(current.getOrderNo(), current.getUserId(), qty, amount, fee, unfreeze)
                : tradeOrderMapper.bookSell(current.getOrderNo(), current.getUserId(), qty, amount, fee);
        if (updated == 0) {
            throw orderBookingFailure(current, "订单记账失败：终态、超撮或冻结不足");
        }
        long newMatchedQty = current.getMatchedQty() + qty;
        int fromStatus = current.getStatus();
        int toStatus = newMatchedQty == current.getEntrustQty()
                ? OrderStateMachine.FILLED : OrderStateMachine.PARTIAL_FILLED;
        if (fromStatus != toStatus) {
            OrderStateMachine.assertTransit(fromStatus, toStatus);
            OrderStatusLog statusLog = new OrderStatusLog();
            statusLog.setOrderNo(current.getOrderNo());
            statusLog.setFromStatus(fromStatus);
            statusLog.setToStatus(toStatus);
            statusLog.setChangeType(1);
            if (statusLogSink != null) {
                statusLog.setId(IdWorker.getId());
                statusLogSink.add(statusLog);
            } else {
                orderStatusLogMapper.insert(statusLog);
            }
        }
        applyBookedState(current, qty, amount, fee, unfreeze, buy, toStatus, newMatchedQty);
        return current;
    }

    /** 条件更新成功后按同一算式回写内存态，省去再次 SELECT 当前读 */
    private static void applyBookedState(TradeOrder order, long qty, BigDecimal amount, BigDecimal fee,
                                         BigDecimal unfreeze, boolean buy, int status, long matchedQty) {
        order.setStatus(status);
        order.setMatchedQty(matchedQty);
        order.setMatchedAmount(order.getMatchedAmount().add(amount));
        order.setFeeAmount(order.getFeeAmount().add(fee));
        if (buy) {
            order.setFrozenAmount(order.getFrozenAmount().subtract(unfreeze));
        } else {
            order.setFrozenQty(order.getFrozenQty() - qty);
        }
        order.setVersion(order.getVersion() + 1);
    }

    private BookingInvariantException orderBookingFailure(TradeOrder current, String reason) {
        return new BookingInvariantException(reason + "，orderNo=" + current.getOrderNo()
                + ", userId=" + current.getUserId() + ", matchedQty=" + current.getMatchedQty()
                + ", entrustQty=" + current.getEntrustQty() + ", status=" + current.getStatus());
    }
}
