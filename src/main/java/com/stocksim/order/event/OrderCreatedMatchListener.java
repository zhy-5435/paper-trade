package com.stocksim.order.event;

import com.stocksim.match.engine.MatchDispatcher;
import com.stocksim.match.engine.MatchStats;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class OrderCreatedMatchListener {

    private static final Logger log = LoggerFactory.getLogger(OrderCreatedMatchListener.class);

    private final MatchDispatcher dispatcher;
    private final MatchStats stats;

    public OrderCreatedMatchListener(MatchDispatcher dispatcher, MatchStats stats) {
        this.dispatcher = dispatcher;
        this.stats = stats;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderCreated(OrderCreatedEvent event) {
        Timer.Sample sample = stats.startAcceptDispatch();
        boolean success = false;
        try {
            dispatcher.dispatch(event);
            success = true;
        } catch (Exception e) {
            log.error("下单提交后派发异常, orderNo={}", event.orderNo(), e);
        } finally {
            stats.recordAcceptDispatch(sample, success);
        }
    }
}
