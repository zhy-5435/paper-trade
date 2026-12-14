package com.stocksim.common.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * H2 受理端独立下单 group commit：把多个独立 HTTP 下单请求在服务端攒成一个事务提交，
 * 摊销每单一次 COMMIT/fsync（G4 证据：受理占核心 COMMIT 76.1%/79.0%，服务端 CPU 仅 32~37%）。
 * 默认关闭；关闭时下单路径与历史实现零差异。最终生效值见启动日志 perf-effective-config。
 */
@Component
@ConfigurationProperties(prefix = "stocksim.perf.accept-group-commit")
public class AcceptGroupCommitProperties {

    /** 总开关：false 时控制器直接走原同步单笔事务路径 */
    private boolean enabled = false;

    /** 单批最大订单数（与批量下单/记账微批同量级，不更大） */
    private int maxSize = 16;

    /** 首单入队后的攒批窗口（毫秒）：到 maxSize 或窗口到期即提交 */
    private long maxWaitMs = 2;

    /** 协调队列容量（有界）：满则该请求降级走原同步路径，不拒绝、不积压 */
    private int queueCapacity = 4096;

    /** DeferredResult 响应超时（毫秒）：兜底防悬挂，超时后客户端按幂等键重试 */
    private long responseTimeoutMs = 10000;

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

    public long getMaxWaitMs() {
        return maxWaitMs;
    }

    public void setMaxWaitMs(long maxWaitMs) {
        this.maxWaitMs = maxWaitMs;
    }

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(int queueCapacity) {
        this.queueCapacity = queueCapacity;
    }

    public long getResponseTimeoutMs() {
        return responseTimeoutMs;
    }

    public void setResponseTimeoutMs(long responseTimeoutMs) {
        this.responseTimeoutMs = responseTimeoutMs;
    }
}