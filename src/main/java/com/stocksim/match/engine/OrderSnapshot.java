package com.stocksim.match.engine;

import com.stocksim.order.entity.TradeOrder;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** T1 提交后的新单快照：事件路径直接入盘，免二次回读（重建/补派发仍以 DB 为权威）。 */
public record OrderSnapshot(long orderId, String orderNo, Long userId, String stockCode,
                            int direction, BigDecimal price, long qty, LocalDateTime createTime) {

    public static OrderSnapshot from(TradeOrder order) {
        return from(order, order.getEntrustQty());
    }

    public static OrderSnapshot from(TradeOrder order, long remain) {
        long orderId = order.getId() == null ? 0L : order.getId();
        return new OrderSnapshot(orderId, order.getOrderNo(), order.getUserId(), order.getStockCode(),
                order.getDirection(), order.getEntrustPrice(), remain, order.getCreateTime());
    }
}
