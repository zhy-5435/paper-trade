package com.stocksim.match.engine;

import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.event.OrderCreatedEvent;

import java.util.concurrent.CompletableFuture;

public interface MatchDispatcher {

    void dispatch(OrderCreatedEvent event);

    void dispatchSweep(String stockCode, String orderNo);

    default void dispatchSweep(OrderSnapshot snapshot) {
        dispatchSweep(snapshot.stockCode(), snapshot.orderNo());
    }

    default void tick(String stockCode) {
    }

    default void calibrateStockStatuses() {
    }

    boolean contains(String stockCode, String orderNo);

    default boolean usesRegistry() {
        return false;
    }

    default boolean isAsync() {
        return false;
    }

    default CompletableFuture<OrderResponse> submitCancel(Long userId, String stockCode, String orderNo) {
        throw new UnsupportedOperationException("legacy dispatcher executes cancel inline");
    }

    default CompletableFuture<Boolean> submitExpire(String stockCode, String orderNo) {
        throw new UnsupportedOperationException("legacy dispatcher executes expire inline");
    }

    void removeFromBook(String stockCode, String orderNo);

    void drainAndHalt();

    void resume();

    MatchStats stats();
}
