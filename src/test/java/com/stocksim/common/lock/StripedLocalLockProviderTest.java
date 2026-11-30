package com.stocksim.common.lock;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StripedLocalLockProviderTest {

    @Test
    void 同一key复用条带锁() {
        StripedLocalLockProvider provider = new StripedLocalLockProvider(1024);

        assertThat(provider.stockLock("600000")).isSameAs(provider.stockLock("600000"));
        assertThat(provider.accountLock(2L)).isSameAs(provider.accountLock(2L));
        assertThat(provider.stockLock("600000")).isInstanceOf(ReentrantLock.class);
        assertThat(provider.stripeCount()).isEqualTo(1024);
    }

    @Test
    void 条带总数有界() {
        StripedLocalLockProvider provider = new StripedLocalLockProvider(16);
        Set<Lock> distinct = new HashSet<>();
        for (int i = 0; i < 5000; i++) {
            distinct.add(provider.accountLock((long) i));
        }
        assertThat(distinct).hasSizeLessThanOrEqualTo(16);
    }

    @Test
    void 非法条带数拒绝() {
        assertThatThrownBy(() -> new StripedLocalLockProvider(1000))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
