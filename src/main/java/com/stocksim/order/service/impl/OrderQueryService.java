package com.stocksim.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.PageResult;
import com.stocksim.common.Pages;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

@Service
public class OrderQueryService {

    private final TradeOrderMapper tradeOrderMapper;

    public OrderQueryService(TradeOrderMapper tradeOrderMapper) {
        this.tradeOrderMapper = tradeOrderMapper;
    }

    public PageResult<OrderResponse> listOrders(Long userId, long page, long size, Integer status,
                                                LocalDateTime startTime, LocalDateTime endTime) {
        Page<TradeOrder> result = tradeOrderMapper.selectPage(
                Pages.normalize(page, size),
                new LambdaQueryWrapper<TradeOrder>()
                        .eq(TradeOrder::getUserId, userId)
                        .eq(status != null, TradeOrder::getStatus, status)
                        .ge(startTime != null, TradeOrder::getCreateTime, startTime)
                        .le(endTime != null, TradeOrder::getCreateTime, endTime)
                        .orderByDesc(TradeOrder::getCreateTime)
                        .orderByDesc(TradeOrder::getId));
        List<OrderResponse> records = result.getRecords().stream().map(this::toResponse).toList();
        return PageResult.of(records, result.getTotal(), result.getCurrent(), result.getSize());
    }

    public List<OrderResponse> listOpenOrders(Long userId, int limit) {
        int bounded = Math.max(1, Math.min(limit, 200));
        return tradeOrderMapper.selectOpenOrders(userId, bounded).stream().map(this::toResponse).toList();
    }

    public OrderResponse getOrder(Long userId, String orderNo) {
        TradeOrder order = tradeOrderMapper.selectOne(
                new LambdaQueryWrapper<TradeOrder>()
                        .eq(TradeOrder::getUserId, userId)
                        .eq(TradeOrder::getOrderNo, orderNo));
        if (order == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "订单不存在");
        }
        return toResponse(order);
    }

    public OrderResponse requireByRequest(Long userId, String requestId) {
        TradeOrder order = tradeOrderMapper.selectOne(
                new LambdaQueryWrapper<TradeOrder>()
                        .eq(TradeOrder::getUserId, userId)
                        .eq(TradeOrder::getRequestId, requestId));
        if (order == null) {
            throw new BizException(ErrorCode.SYSTEM_BUSY, "幂等订单丢失");
        }
        return toResponse(order);
    }

    public OrderResponse findByRequestForUpdate(Long userId, String requestId) {
        TradeOrder order = tradeOrderMapper.selectByRequestIdForUpdate(userId, requestId);
        return order == null ? null : toResponse(order);
    }

    public OrderResponse toResponse(TradeOrder order) {
        return new OrderResponse(order.getOrderNo(), order.getStockCode(), order.getDirection(),
                order.getOrderType(), order.getEntrustPrice(), order.getEntrustQty(), order.getMatchedQty(),
                order.getMatchedAmount(), order.getFrozenAmount(), order.getFrozenQty(), order.getFeeAmount(),
                order.getStatus(), order.getTradeDate(), order.getExpireTime(), order.getRejectReason(),
                order.getCreateTime());
    }
}
