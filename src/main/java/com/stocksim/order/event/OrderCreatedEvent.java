package com.stocksim.order.event;

import com.stocksim.match.engine.OrderSnapshot;

/** 下单事务提交后发布；事件携带 T1 快照，match 模块 AFTER_COMMIT 监听直接入盘免回读 */
public record OrderCreatedEvent(OrderSnapshot order) {

    public String stockCode() {
        return order.stockCode();
    }

    public String orderNo() {
        return order.orderNo();
    }
}
