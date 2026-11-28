package com.stocksim.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.lock.LockProvider;
import com.stocksim.match.engine.MatchDispatcher;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.service.OrderCancelCore;
import com.stocksim.order.util.OrderStateMachine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Lock;

@Service
public class OrderCancelService {

    private static final Logger log = LoggerFactory.getLogger(OrderCancelService.class);
    private static final long COMMAND_TIMEOUT_SECONDS = 3;

    private final TradeOrderMapper tradeOrderMapper;
    private final OrderCancelCore cancelCore;
    private final MatchDispatcher dispatcher;
    private final LockProvider lockProvider;

    public OrderCancelService(TradeOrderMapper tradeOrderMapper, OrderCancelCore cancelCore,
                              MatchDispatcher dispatcher, LockProvider lockProvider) {
        this.tradeOrderMapper = tradeOrderMapper;
        this.cancelCore = cancelCore;
        this.dispatcher = dispatcher;
        this.lockProvider = lockProvider;
    }

    public OrderResponse cancelByUser(Long userId, String orderNo) {
        TradeOrder order = tradeOrderMapper.selectOne(byOrderNo(orderNo));
        if (order == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "订单不存在");
        }
        if (!order.getUserId().equals(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "无权操作他人订单");
        }
        if (!isOpen(order)) {
            throw new BizException(ErrorCode.CANCEL_NOT_ALLOWED, "当前状态不允许撤单");
        }
        if (dispatcher.isAsync()) {
            return awaitCancel(dispatcher.submitCancel(userId, order.getStockCode(), orderNo));
        }
        return cancelInline(userId, orderNo, order.getStockCode());
    }

    private OrderResponse cancelInline(Long userId, String orderNo, String stockCode) {
        Lock lock = lockProvider.stockLock(stockCode);
        boolean acquired;
        try {
            acquired = lock.tryLock(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(ErrorCode.MATCH_CONFLICT, "撤单繁忙，请重试");
        } catch (RuntimeException e) {
            throw new BizException(ErrorCode.SYSTEM_BUSY, "系统繁忙，请重试");
        }
        if (!acquired) {
            throw new BizException(ErrorCode.MATCH_CONFLICT, "撤单繁忙，请重试");
        }
        try {
            OrderResponse response = cancelCore.cancel(userId, orderNo);
            dispatcher.removeFromBook(stockCode, orderNo);
            return response;
        } finally {
            lock.unlock();
        }
    }

    private OrderResponse awaitCancel(CompletableFuture<OrderResponse> future) {
        try {
            return future.get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(ErrorCode.MATCH_CONFLICT, "撤单繁忙，请重试");
        } catch (TimeoutException e) {
            throw new BizException(ErrorCode.MATCH_CONFLICT, "撤单繁忙，请重试");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof BizException biz) {
                throw biz;
            }
            throw new BizException(ErrorCode.SYSTEM_BUSY, "系统繁忙，请重试");
        }
    }

    public boolean expireOne(String orderNo, String stockCode) {
        if (dispatcher.isAsync()) {
            try {
                return dispatcher.submitExpire(stockCode, orderNo)
                        .get(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("过期撤单等待被中断, 跳过待重跑, orderNo={}", orderNo);
                return false;
            } catch (Exception e) {
                log.warn("过期撤单执行失败, 跳过待重跑, orderNo={}", orderNo, e);
                return false;
            }
        }
        return expireInline(orderNo, stockCode);
    }

    private boolean expireInline(String orderNo, String stockCode) {
        Lock lock = lockProvider.stockLock(stockCode);
        boolean acquired;
        try {
            acquired = lock.tryLock(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("过期撤单加锁被中断, 跳过待重跑, orderNo={}", orderNo);
            return false;
        } catch (RuntimeException e) {
            log.warn("过期撤单加锁故障, 跳过待重跑, orderNo={}", orderNo);
            return false;
        }
        if (!acquired) {
            log.warn("过期撤单加锁超时, 跳过待重跑, orderNo={}", orderNo);
            return false;
        }
        try {
            boolean expired = cancelCore.expire(orderNo);
            if (expired) {
                dispatcher.removeFromBook(stockCode, orderNo);
            }
            return expired;
        } finally {
            lock.unlock();
        }
    }

    private static LambdaQueryWrapper<TradeOrder> byOrderNo(String orderNo) {
        return new LambdaQueryWrapper<TradeOrder>().eq(TradeOrder::getOrderNo, orderNo);
    }

    private static boolean isOpen(TradeOrder order) {
        return order.getStatus() == OrderStateMachine.PENDING
                || order.getStatus() == OrderStateMachine.PARTIAL_FILLED;
    }
}
