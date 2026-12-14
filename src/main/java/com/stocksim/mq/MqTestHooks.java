package com.stocksim.mq;

import com.stocksim.common.properties.MqProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * MQ 测试钩子（R2规划 Q5，stocksim.mq.test-mode 默认关）：支撑 B6 在途撤单 / B10 回查手动用例。
 * - consumePaused：消费者暂停（抛异常挂起队列，恢复后补齐记账）
 * - unknownOnce：BUY 本地执行器落库后一次性返回 UNKNOWN，模拟 F2 触发回查 COMMIT
 * test-mode 关闭时所有钩子恒为无操作，生产路径零影响。
 */
@Component
@ConditionalOnProperty(prefix = "stocksim.deal", name = "notify", havingValue = "mq", matchIfMissing = true)
public class MqTestHooks {

    private static final Logger log = LoggerFactory.getLogger(MqTestHooks.class);

    private final MqProperties mqProperties;
    private final AtomicBoolean consumePaused = new AtomicBoolean(false);
    private final AtomicBoolean unknownOnce = new AtomicBoolean(false);
    private final AtomicBoolean notifyDisabledOnce = new AtomicBoolean(false);
    private final AtomicBoolean notifyPaused = new AtomicBoolean();
    private final AtomicBoolean batchFlushPaused = new AtomicBoolean();
    private final AtomicInteger consumePauseHits = new AtomicInteger();
    private final AtomicInteger notifyPauseHits = new AtomicInteger();
    private final AtomicInteger batchFlushPauseHits = new AtomicInteger();
    private volatile CountDownLatch notifyResume = new CountDownLatch(1);
    private volatile CountDownLatch batchFlushResume = new CountDownLatch(1);

    public MqTestHooks(MqProperties mqProperties) {
        this.mqProperties = mqProperties;
    }

    public boolean isConsumePaused() {
        return mqProperties.isTestMode() && consumePaused.get();
    }

    public synchronized void pauseConsume() {
        if (mqProperties.isTestMode() && consumePaused.compareAndSet(false, true)) {
            consumePauseHits.set(0);
        }
    }

    public synchronized void resumeConsume() {
        consumePaused.set(false);
    }

    public boolean awaitConsumePaused(long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (consumePauseHits.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        return consumePauseHits.get() > 0;
    }

    public void markConsumePaused() {
        if (isConsumePaused()) {
            consumePauseHits.incrementAndGet();
            log.warn("[test-mode] 消费暂停窗口已命中，消息保留待重启后重试");
        }
    }

    public synchronized void pauseNotify() {
        if (mqProperties.isTestMode() && notifyPaused.compareAndSet(false, true)) {
            notifyPauseHits.set(0);
            notifyResume = new CountDownLatch(1);
        }
    }

    public void markNotifyPaused() {
        if (mqProperties.isTestMode() && notifyPaused.get()) {
            notifyPauseHits.incrementAndGet();
            log.warn("[test-mode] 成交通知窗口已暂停，等待重启后的记账任务补偿");
        }
    }

    public boolean isNotifyPaused() {
        return mqProperties.isTestMode() && notifyPaused.get();
    }

    public void awaitNotifyGate() throws InterruptedException {
        awaitNotifyGate(0);
    }

    public boolean awaitNotifyGate(long timeoutMs) throws InterruptedException {
        CountDownLatch resume;
        synchronized (this) {
            if (!isNotifyPaused()) {
                return true;
            }
            markNotifyPaused();
            resume = notifyResume;
        }
        if (timeoutMs <= 0) {
            resume.await();
            return true;
        }
        return resume.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    public boolean awaitNotifyPaused(long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (notifyPauseHits.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        return notifyPauseHits.get() > 0;
    }

    public synchronized void resumeNotify() {
        if (notifyPaused.compareAndSet(true, false)) {
            notifyResume.countDown();
        }
    }

    public synchronized void pauseBatchFlush() {
        if (mqProperties.isTestMode() && batchFlushPaused.compareAndSet(false, true)) {
            batchFlushPauseHits.set(0);
            batchFlushResume = new CountDownLatch(1);
            log.warn("[test-mode] 批量记账提交窗口已暂停，制造 ACK 后未提交崩溃窗口");
        }
    }

    public boolean isBatchFlushPaused() {
        return mqProperties.isTestMode() && batchFlushPaused.get();
    }

    public void awaitBatchGate() throws InterruptedException {
        CountDownLatch resume;
        synchronized (this) {
            if (!isBatchFlushPaused()) {
                return;
            }
            batchFlushPauseHits.incrementAndGet();
            resume = batchFlushResume;
        }
        resume.await();
    }

    public boolean awaitBatchFlushPaused(long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (batchFlushPauseHits.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        return batchFlushPauseHits.get() > 0;
    }

    public synchronized void resumeBatchFlush() {
        if (batchFlushPaused.compareAndSet(true, false)) {
            batchFlushResume.countDown();
        }
    }

    /** 取走一次性 UNKNOWN 标记（仅 test-mode）：BUY 执行器落库后返回 UNKNOWN 触发回查 */
    public boolean consumeUnknownOnce() {
        return mqProperties.isTestMode() && unknownOnce.getAndSet(false);
    }

    public void armUnknownOnce() {
        if (mqProperties.isTestMode()) {
            unknownOnce.set(true);
        }
    }

    public boolean consumeNotifyDisabledOnce() {
        return mqProperties.isTestMode() && notifyDisabledOnce.getAndSet(false);
    }

    public void armNotifyDisabledOnce() {
        if (mqProperties.isTestMode()) {
            notifyDisabledOnce.set(true);
        }
    }
}