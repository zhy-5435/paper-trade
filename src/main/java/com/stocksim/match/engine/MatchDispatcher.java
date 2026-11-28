package com.stocksim.match.engine;

import com.stocksim.order.event.OrderCreatedEvent;

public interface MatchDispatcher {

    void dispatch(OrderCreatedEvent event);

    /** Sweeper 补触发：legacy 回读 DB 重算 remain；striped 下发携带重算 remain 的命令 */
    void dispatchSweep(String stockCode, String orderNo);

    boolean contains(String stockCode, String orderNo);

    void drainAndHalt();

    void resume();

    MatchStats stats();
}
