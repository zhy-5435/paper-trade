package com.stocksim.match.notify;

import com.stocksim.common.properties.MqProperties;
import com.stocksim.match.engine.DealContext;
import com.stocksim.mq.DealMessageProducer;
import com.stocksim.mq.MqTestHooks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JournalDealNotifierTest {

    @Mock
    private ObjectProvider<DealMessageProducer> producerProvider;
    @Mock
    private ObjectProvider<MqTestHooks> hooksProvider;
    @Mock
    private DealMessageProducer producer;

    @Test
    void shutdownConditionReleasesPausedNotificationWithoutSending() throws Exception {
        MqProperties properties = new MqProperties();
        properties.setTestMode(true);
        MqTestHooks hooks = new MqTestHooks(properties);
        when(producerProvider.getIfAvailable()).thenReturn(producer);
        when(hooksProvider.getIfAvailable()).thenReturn(hooks);
        JournalDealNotifier notifier = new JournalDealNotifier(producerProvider, hooksProvider);
        hooks.pauseNotify();
        AtomicBoolean proceed = new AtomicBoolean(true);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var sending = executor.submit(() -> notifier.onDealCommitted(context(), proceed::get));
            assertThat(hooks.awaitNotifyPaused(1_000)).isTrue();

            proceed.set(false);

            sending.get(1, TimeUnit.SECONDS);
            verifyNoInteractions(producer);
        } finally {
            proceed.set(false);
            hooks.resumeNotify();
            executor.shutdownNow();
        }
    }

    @Test
    void resumedNotificationSendsSingleDealMessage() {
        MqProperties properties = new MqProperties();
        properties.setTestMode(true);
        MqTestHooks hooks = new MqTestHooks(properties);
        when(producerProvider.getIfAvailable()).thenReturn(producer);
        when(hooksProvider.getIfAvailable()).thenReturn(hooks);
        JournalDealNotifier notifier = new JournalDealNotifier(producerProvider, hooksProvider);
        hooks.pauseNotify();
        hooks.resumeNotify();

        notifier.onDealCommitted(context());

        verify(producer).asyncSendDeal(context());
        verify(producer, org.mockito.Mockito.never())
                .asyncSendOrderlyByUser(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    private DealContext context() {
        return new DealContext("D1", 1, "600000", new BigDecimal("10.00"), 100,
                "B1", "S1", 1L, 2L);
    }
}
