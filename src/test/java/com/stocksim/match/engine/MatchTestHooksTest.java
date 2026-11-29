package com.stocksim.match.engine;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class MatchTestHooksTest {

    @Test
    void repeatedWorkerPauseReleasesExistingWaiterOnResume() throws Exception {
        MatchTestHooks hooks = new MatchTestHooks();
        hooks.pauseWorker();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            try {
                hooks.awaitWorkerGate();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        waiter.start();
        assertThat(hooks.awaitWorkerPaused(1_000)).isTrue();

        hooks.pauseWorker();
        hooks.resumeWorker();
        waiter.join(1_000);

        assertThat(waiter.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
    }

    @Test
    void repeatedDispatchPausePreservesObservedHit() throws Exception {
        MatchTestHooks hooks = new MatchTestHooks();
        hooks.pauseDispatch();
        assertThat(hooks.skipDispatch()).isTrue();

        hooks.pauseDispatch();

        assertThat(hooks.awaitDispatchPaused(100)).isTrue();
        hooks.resumeDispatch();
        assertThat(hooks.skipDispatch()).isFalse();
    }

    @Test
    void boundedWorkerWaitTimesOutWithoutReleasingPause() throws Exception {
        MatchTestHooks hooks = new MatchTestHooks();
        hooks.pauseWorker();

        assertThat(hooks.awaitWorkerGate(20)).isFalse();
        assertThat(hooks.isWorkerPaused()).isTrue();
        assertThat(hooks.awaitWorkerPaused(100)).isTrue();

        hooks.resumeWorker();
        assertThat(hooks.awaitWorkerGate(20)).isTrue();
    }

    @Test
    void repeatedAckPausePreservesObservedHit() throws Exception {
        MatchTestHooks hooks = new MatchTestHooks();
        hooks.pauseAck();
        hooks.markAckPaused();
        hooks.pauseAck();

        assertThat(hooks.awaitAckPaused(100)).isTrue();
        hooks.resumeAck();
        assertThat(hooks.isAckPaused()).isFalse();
    }
}
