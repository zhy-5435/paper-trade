package com.stocksim.mq;

import com.stocksim.common.properties.MqProperties;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class MqTestHooksTest {

    @Test
    void repeatedNotifyPauseReleasesExistingWaiterOnResume() throws Exception {
        MqProperties properties = new MqProperties();
        properties.setTestMode(true);
        MqTestHooks hooks = new MqTestHooks(properties);
        hooks.pauseNotify();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                hooks.awaitNotifyGate();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        waiter.start();
        assertThat(hooks.awaitNotifyPaused(1_000)).isTrue();

        hooks.pauseNotify();
        hooks.resumeNotify();
        waiter.join(1_000);

        assertThat(waiter.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
    }

    @Test
    void repeatedConsumePausePreservesObservedHit() throws Exception {
        MqProperties properties = new MqProperties();
        properties.setTestMode(true);
        MqTestHooks hooks = new MqTestHooks(properties);
        hooks.pauseConsume();
        hooks.markConsumePaused();

        hooks.pauseConsume();

        assertThat(hooks.awaitConsumePaused(100)).isTrue();
        hooks.resumeConsume();
        assertThat(hooks.isConsumePaused()).isFalse();
    }

    @Test
    void boundedNotifyWaitTimesOutWithoutReleasingPause() throws Exception {
        MqProperties properties = new MqProperties();
        properties.setTestMode(true);
        MqTestHooks hooks = new MqTestHooks(properties);
        hooks.pauseNotify();

        assertThat(hooks.awaitNotifyGate(20)).isFalse();
        assertThat(hooks.isNotifyPaused()).isTrue();
        assertThat(hooks.awaitNotifyPaused(100)).isTrue();

        hooks.resumeNotify();
        assertThat(hooks.awaitNotifyGate(20)).isTrue();
    }
}
