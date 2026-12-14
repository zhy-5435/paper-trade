package com.stocksim.order.dto;

import com.stocksim.common.BizException;

/**
 * H2 跨用户组批受理的单条结果。与批量下单不同：独立下单接口的失败语义是抛出业务异常
 * （由全局异常处理器转成错误响应），因此失败以 BizException 形式回传给协调器逐条抛出，
 * 保持 HTTP 响应与同步路径完全一致。幂等命中按成功返回既有订单。
 */
public record CoalescedOrderResult(String requestId, OrderResponse response, BizException failure) {

    public static CoalescedOrderResult accepted(String requestId, OrderResponse response) {
        return new CoalescedOrderResult(requestId, response, null);
    }

    public static CoalescedOrderResult rejected(String requestId, BizException failure) {
        return new CoalescedOrderResult(requestId, null, failure);
    }

    public boolean isAccepted() {
        return failure == null;
    }
}