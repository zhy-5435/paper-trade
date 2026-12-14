package com.stocksim.common.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 批次 B 记账微批开关：G3 验证后标准 application.yml 显式 enabled=true；max-size=1 等价关闭攒批但保留执行器。最终生效值以启动日志 perf-effective-config 为准。 */
@ConfigurationProperties(prefix = "stocksim.booking.batch")
public class BookingBatchProperties {

    private boolean enabled = true;
    private int maxSize = 16;
    private int maxWaitMs = 2;
    private int queueCapacity = 4096;
    private int retryAttempts = 3;
    private long retryBackoffMs = 50;
    private long idleTimeoutMs = 30_000;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getMaxSize() {
        return maxSize;
    }

    public void setMaxSize(int maxSize) {
        this.maxSize = maxSize;
    }

    public int getMaxWaitMs() {
        return maxWaitMs;
    }

    public void setMaxWaitMs(int maxWaitMs) {
        this.maxWaitMs = maxWaitMs;
    }

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(int queueCapacity) {
        this.queueCapacity = queueCapacity;
    }

    public int getRetryAttempts() {
        return retryAttempts;
    }

    public void setRetryAttempts(int retryAttempts) {
        this.retryAttempts = retryAttempts;
    }

    public long getRetryBackoffMs() {
        return retryBackoffMs;
    }

    public void setRetryBackoffMs(long retryBackoffMs) {
        this.retryBackoffMs = retryBackoffMs;
    }

    public long getIdleTimeoutMs() {
        return idleTimeoutMs;
    }

    public void setIdleTimeoutMs(long idleTimeoutMs) {
        this.idleTimeoutMs = idleTimeoutMs;
    }
}
