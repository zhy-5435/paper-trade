package com.stocksim.common.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "stocksim.stock")
public class StockProperties {

    private LocalCache localCache = new LocalCache();

    public LocalCache getLocalCache() {
        return localCache;
    }

    public void setLocalCache(LocalCache localCache) {
        this.localCache = localCache;
    }

    public static class LocalCache {

        private boolean enabled = true;
        private long ttlMs = 60000;
        private int maxSize = 5000;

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
                throw new IllegalArgumentException("stocksim.stock.local-cache.ttl-ms 必须大于 0");
            }
            this.ttlMs = ttlMs;
        }

        public int getMaxSize() {
            return maxSize;
        }

        public void setMaxSize(int maxSize) {
            if (maxSize < 1) {
                throw new IllegalArgumentException("stocksim.stock.local-cache.max-size 必须大于 0");
            }
            this.maxSize = maxSize;
        }
    }
}
