package com.stocksim.match.engine;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Component
@ConditionalOnProperty(prefix = "stocksim.match", name = "test-mode", havingValue = "true")
public class MatchTestHooks {

    private final AtomicBoolean journalPaused = new AtomicBoolean();
    private final AtomicInteger commitFailures = new AtomicInteger();

    public boolean isEnabled() {
        return true;
    }

    public boolean isJournalPaused() {
        return journalPaused.get();
    }

    public void pauseJournal() {
        journalPaused.set(true);
    }

    public void resumeJournal() {
        journalPaused.set(false);
    }

    public void armFailOnce() {
        commitFailures.set(1);
    }

    public void armRetryExhaustion(int retry) {
        commitFailures.set(retry + 1);
    }

    public boolean consumeCommitFailure() {
        int remaining = commitFailures.get();
        if (remaining <= 0) {
            return false;
        }
        commitFailures.compareAndSet(remaining, remaining - 1);
        return true;
    }
}
