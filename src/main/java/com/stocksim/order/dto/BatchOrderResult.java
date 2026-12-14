package com.stocksim.order.dto;

import com.stocksim.common.ErrorCode;

/**
 * 批量下单逐笔结果：成功返回订单，失败返回业务码与原因；整批共用一个数据库事务。
 */
public record BatchOrderResult(String requestId, int code, String message, OrderResponse order) {

    public static BatchOrderResult accepted(String requestId, OrderResponse order) {
        return new BatchOrderResult(requestId, ErrorCode.SUCCESS.getCode(),
                ErrorCode.SUCCESS.getMessage(), order);
    }

    public static BatchOrderResult rejected(String requestId, ErrorCode errorCode, String message) {
        return new BatchOrderResult(requestId, errorCode.getCode(), message, null);
    }
}
