package com.stocksim.match.engine;

import com.stocksim.order.event.OrderCreatedEvent;

public interface MatchDispatcher {

    void dispatch(OrderCreatedEvent event);

    boolean contains(String stockCode, String orderNo);

    void drainAndHalt();

    void resume();

    MatchStats stats();
}
