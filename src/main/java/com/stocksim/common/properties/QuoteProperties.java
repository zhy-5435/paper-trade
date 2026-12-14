package com.stocksim.common.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;

@ConfigurationProperties(prefix = "stocksim.quote")
public class QuoteProperties {

    private long refreshIntervalMs = 3000;
    private BigDecimal walkStepRatio = new BigDecimal("0.002");
    private LocalReadCache localReadCache = new LocalReadCache();

    public LocalReadCache getLocalReadCache() {
        return localReadCache;
    }

    public void setLocalReadCache(LocalReadCache localReadCache) {
        this.localReadCache = localReadCache;
    }

    public long getRefreshIntervalMs() {
        return refreshIntervalMs;
    }

    public void setRefreshIntervalMs(long refreshIntervalMs) {
        this.refreshIntervalMs = refreshIntervalMs;
    }

    public BigDecimal getWalkStepRatio() {
        return walkStepRatio;
    }

    public void setWalkStepRatio(BigDecimal walkStepRatio) {
        this.walkStepRatio = walkStepRatio;
    }

    public static class LocalReadCache {

        private boolean enabled = true;
        private long ttlMs = 1000;
        private int maxSize = 10000;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getTtlMs() {
            return ttlMs;
        }

        public void setTtlMs(long ttlMs) {
            if (ttlMs < 1) {
                throw new IllegalArgumentException("stocksim.quote.local-read-cache.ttl-ms 必须大于 0");
            }
            this.ttlMs = ttlMs;
        }

        public int getMaxSize() {
            return maxSize;
        }

        public void setMaxSize(int maxSize) {
            if (maxSize < 1) {
                throw new IllegalArgumentException("stocksim.quote.local-read-cache.max-size 必须大于 0");
            }
            this.maxSize = maxSize;
        }
    }
}