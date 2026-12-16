package com.stocksim.match.engine;

import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.event.OrderCreatedEvent;

import java.util.concurrent.CompletableFuture;

public interface MatchDispatcher {

    void dispatch(OrderCreatedEvent event);

    void dispatchSweep(OrderSnapshot snapshot);

    default void tick(String stockCode) {
    }

    default void calibrateStockStatuses() {
    }

    boolean contains(String stockCode, String orderNo);

    CompletableFuture<OrderResponse> submitCancel(Long userId, String stockCode, String orderNo);

    CompletableFuture<Boolean> submitExpire(String stockCode, String orderNo);

    void drainAndHalt();

    void resume();
}
