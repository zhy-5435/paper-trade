package com.stocksim.match.engine;

import com.stocksim.match.book.OrderBook;
import com.stocksim.order.event.OrderCreatedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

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
        OrderCreatedEvent event = new OrderCreatedEvent("600000", "O1");

        dispatcher.dispatch(event);

        verify(engine).onOrderCreated(event);
    }

    @Test
    void readsBookMembershipThroughFacade() {
        LegacyDispatcher dispatcher = new LegacyDispatcher(engine, stats);
        when(engine.bookOf("600000")).thenReturn(book);
        when(book.contains("O1")).thenReturn(true);

        assertThat(dispatcher.contains("600000", "O1")).isTrue();
    }
}
