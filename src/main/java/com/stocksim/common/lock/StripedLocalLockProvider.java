package com.stocksim.common.lock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 生产单实例本地锁（N3 Q6）：固定条带有界数组，按 key 哈希复用 ReentrantLock。
 * 仅单 JVM 有效；集群多实例必须切 stocksim.lock.provider=redisson（第三轮登记边界）。
 */
@Component
@ConditionalOnProperty(prefix = "stocksim.lock", name = "provider", havingValue = "local", matchIfMissing = true)
public class StripedLocalLockProvider implements LockProvider {

    static final int DEFAULT_STRIPES = 1024;

    private final Lock[] stripes;
    private final int mask;

    public StripedLocalLockProvider() {
        this(DEFAULT_STRIPES);
    }

    StripedLocalLockProvider(int stripes) {
        if (stripes <= 0 || Integer.bitCount(stripes) != 1) {
            throw new IllegalArgumentException("stripe count must be a positive power of two");
        }
        this.stripes = new Lock[stripes];
        for (int i = 0; i < stripes; i++) {
            this.stripes[i] = new ReentrantLock();
        }
        this.mask = stripes - 1;
    }

    @Override
    public Lock stockLock(String stockCode) {
        return stripes[spread(stockCode.hashCode() ^ 0x53544b5a) & mask];
    }

    @Override
    public Lock accountLock(Long userId) {
        return stripes[spread(Long.hashCode(userId) ^ 0x41434354) & mask];
    }

    @Override
    public Lock settlementLeaderLock() {
        return stripes[spread(0x53455454) & mask];
    }

    int stripeCount() {
        return stripes.length;
    }

    private static int spread(int h) {
        h ^= h >>> 16;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        h *= 0xc2b2ae35;
        h ^= h >>> 16;
        return h;
    }
}
