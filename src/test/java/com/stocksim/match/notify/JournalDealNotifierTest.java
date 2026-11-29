package com.stocksim.match.notify;

import com.stocksim.match.engine.DealContext;
import com.stocksim.mq.DealMessageProducer;
import com.stocksim.mq.MqTestHooks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JournalDealNotifierTest {

    @Mock
    private ObjectProvider<DealMessageProducer> producerProvider;
    @Mock
    private DealMessageProducer producer;
    @Mock
    private ObjectProvider<MqTestHooks> testHooksProvider;
    @Mock
    private MqTestHooks testHooks;

    private JournalDealNotifier notifier;

    @BeforeEach
    void setUp() {
        when(producerProvider.getIfAvailable()).thenReturn(producer);
        when(testHooksProvider.getIfAvailable()).thenReturn(testHooks);
        notifier = new JournalDealNotifier(producerProvider, testHooksProvider);
    }

    @Test
    void sendsBothSidesAfterCommit() {
        notifier.onDealCommitted(context());

        verify(producer).asyncSendOrderlyByUser(context(), true);
        verify(producer).asyncSendOrderlyByUser(context(), false);
    }

    @Test
    void buyFailureStillAttemptsSell() {
        doThrow(new IllegalStateException("send failed")).when(producer).asyncSendOrderlyByUser(any(), eq(true));

        notifier.onDealCommitted(context());

        verify(producer).asyncSendOrderlyByUser(context(), true);
        verify(producer).asyncSendOrderlyByUser(context(), false);
    }

    @Test
    void missingProducerLeavesDurableTasksForCompensation() {
        when(producerProvider.getIfAvailable()).thenReturn(null);
        notifier = new JournalDealNotifier(producerProvider, testHooksProvider);

        notifier.onDealCommitted(context());

        verifyNoInteractions(producer);
    }

    @Test
    void disabledOnceSkipsBothSidesForCompensation() {
        when(testHooks.consumeNotifyDisabledOnce()).thenReturn(true);

        notifier.onDealCommitted(context());

        verifyNoInteractions(producer);
    }

    private DealContext context() {
        return new DealContext("D1", 1L, "600000", new BigDecimal("9.90"), 100, "B1", "S1", 101L, 202L);
    }
}
