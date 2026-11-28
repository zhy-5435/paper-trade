package com.stocksim.match.engine;

import com.stocksim.order.event.OrderCreatedEvent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "stocksim.match", name = "engine", havingValue = "legacy", matchIfMissing = true)
public class LegacyDispatcher implements MatchDispatcher {

    private final MatchEngine engine;
    private final MatchStats stats;

    public LegacyDispatcher(MatchEngine engine, MatchStats stats) {
        this.engine = engine;
        this.stats = stats;
    }

    @Override
    public void dispatch(OrderCreatedEvent event) {
        engine.onNewOrder(event.order());
    }

    @Override
    public void dispatchSweep(String stockCode, String orderNo) {
        engine.onNewOrder(stockCode, orderNo);
    }

    @Override
    public boolean contains(String stockCode, String orderNo) {
        return engine.bookOf(stockCode).contains(orderNo);
    }

    @Override
    public void removeFromBook(String stockCode, String orderNo) {
        engine.bookOf(stockCode).remove(orderNo);
    }

    @Override
    public void drainAndHalt() {
    }

    @Override
    public void resume() {
    }

    @Override
    public MatchStats stats() {
        return stats;
    }
}
