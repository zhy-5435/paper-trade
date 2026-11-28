package com.stocksim.match.engine;

import com.stocksim.match.book.OrderBook;
import com.stocksim.order.event.OrderCreatedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LegacyDispatcherTest {

    @Mock
    private MatchEngine engine;
    @Mock
    private MatchStats stats;
    @Mock
    private OrderBook book;

    @Test
    void delegatesLegacyDispatchWithoutChangingBehavior() {
        LegacyDispatcher dispatcher = new LegacyDispatcher(engine, stats);
        OrderSnapshot snapshot = new OrderSnapshot(1L, "O1", 2L, "600000", 1,
                new BigDecimal("10.00"), 100, LocalDateTime.now());
        OrderCreatedEvent event = new OrderCreatedEvent(snapshot);

        dispatcher.dispatch(event);

        verify(engine).onOrderCreated(event);
    }

    @Test
    void sweepDelegatesToDbAuthoritativeNewOrder() {
        LegacyDispatcher dispatcher = new LegacyDispatcher(engine, stats);

        dispatcher.dispatchSweep("600000", "O1");

        verify(engine).onNewOrder("600000", "O1");
    }

    @Test
    void readsBookMembershipThroughFacade() {
        LegacyDispatcher dispatcher = new LegacyDispatcher(engine, stats);
        when(engine.bookOf("600000")).thenReturn(book);
        when(book.contains("O1")).thenReturn(true);

        assertThat(dispatcher.contains("600000", "O1")).isTrue();
    }
}
