package com.stocksim.match.engine;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Component
@ConditionalOnProperty(prefix = "stocksim.match", name = "test-mode", havingValue = "true")
public class MatchTestHooks {

    private final AtomicBoolean journalPaused = new AtomicBoolean();
    private final AtomicInteger commitFailures = new AtomicInteger();
    private volatile CountDownLatch workerResume = new CountDownLatch(1);
    private final AtomicBoolean dispatchPaused = new AtomicBoolean();
    private final AtomicBoolean workerPaused = new AtomicBoolean();
    private final AtomicBoolean ackPaused = new AtomicBoolean();
    private final AtomicInteger dispatchPauses = new AtomicInteger();
    private final AtomicInteger workerPauses = new AtomicInteger();
    private final AtomicInteger ackPauses = new AtomicInteger();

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

    public synchronized void pauseDispatch() {
        if (dispatchPaused.compareAndSet(false, true)) {
            dispatchPauses.set(0);
        }
    }

    public boolean skipDispatch() {
        if (!dispatchPaused.get()) {
            return false;
        }
        dispatchPauses.incrementAndGet();
        return true;
    }

    public boolean awaitDispatchPaused(long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (dispatchPauses.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        return dispatchPauses.get() > 0;
    }

    public void resumeDispatch() {
        dispatchPaused.set(false);
    }

    public synchronized void pauseWorker() {
        if (workerPaused.compareAndSet(false, true)) {
            workerPauses.set(0);
            workerResume = new CountDownLatch(1);
        }
    }

    public boolean isWorkerPaused() {
        return workerPaused.get();
    }

    public void awaitWorkerGate() throws InterruptedException {
        awaitWorkerGate(0);
    }

    public boolean awaitWorkerGate(long timeoutMs) throws InterruptedException {
        CountDownLatch resume;
        synchronized (this) {
            if (!workerPaused.get()) {
                return true;
            }
            workerPauses.incrementAndGet();
            resume = workerResume;
        }
        if (timeoutMs <= 0) {
            resume.await();
            return true;
        }
        return resume.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    public boolean awaitWorkerPaused(long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (workerPauses.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        return workerPauses.get() > 0;
    }

    public synchronized void resumeWorker() {
        if (workerPaused.compareAndSet(true, false)) {
            workerResume.countDown();
        }
    }

    public synchronized void pauseAck() {
        if (ackPaused.compareAndSet(false, true)) {
            ackPauses.set(0);
        }
    }

    public boolean isAckPaused() {
        return ackPaused.get();
    }

    public void markAckPaused() {
        if (ackPaused.get()) {
            ackPauses.incrementAndGet();
        }
    }

    public boolean awaitAckPaused(long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (ackPauses.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        return ackPauses.get() > 0;
    }

    public synchronized void resumeAck() {
        ackPaused.set(false);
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
