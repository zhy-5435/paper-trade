package com.stocksim.common.ratelimit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RateLimiterClientTest {

    private static final String KEY = "rl:ORDER:2";

    @Mock
    private RedissonClient redisson;
    @Mock
    private RRateLimiter limiter;

    private RateLimiterClient client;

    @BeforeEach
    void setUp() {
        client = new RateLimiterClient(redisson);
    }

    @Test
    void 速率写入成功() {
        when(redisson.getRateLimiter(KEY)).thenReturn(limiter);
        assertThat(client.setRate(KEY, 5)).isTrue();
    }

    @Test
    void 速率写入失败返回false不抛出() {
        when(redisson.getRateLimiter(KEY)).thenThrow(new RedisException("redis down"));
        assertThat(client.setRate(KEY, 5)).isFalse();
    }

    @Test
    void 放行与超频() {
        when(redisson.getRateLimiter(KEY)).thenReturn(limiter);
        when(limiter.tryAcquire(1)).thenReturn(true, false);
        assertThat(client.tryAcquire(KEY, 1)).isEqualTo(RateLimiterClient.AcquireResult.ACQUIRED);
        assertThat(client.tryAcquire(KEY, 1)).isEqualTo(RateLimiterClient.AcquireResult.REJECTED);
    }

    @Test
    void 按许可数取用() {
        when(redisson.getRateLimiter(KEY)).thenReturn(limiter);
        when(limiter.tryAcquire(12)).thenReturn(true);
        assertThat(client.tryAcquire(KEY, 12)).isEqualTo(RateLimiterClient.AcquireResult.ACQUIRED);
    }

    @Test
    void 未初始化区分于Redis故障() {
        when(redisson.getRateLimiter(KEY)).thenReturn(limiter);
        // 实测 Redisson 丢 key 时 Lua 断言抛 RedisException("RateLimiter is not initialized")
        when(limiter.tryAcquire(1))
                .thenThrow(new RedisException("ERR Error running script ... RateLimiter is not initialized"))
                .thenThrow(new IllegalStateException("RateLimiter is not initialized"))
                .thenThrow(new RedisException("redis down"));
        assertThat(client.tryAcquire(KEY, 1)).isEqualTo(RateLimiterClient.AcquireResult.NOT_INITIALIZED);
        assertThat(client.tryAcquire(KEY, 1)).isEqualTo(RateLimiterClient.AcquireResult.NOT_INITIALIZED);
        assertThat(client.tryAcquire(KEY, 1)).isEqualTo(RateLimiterClient.AcquireResult.UNAVAILABLE);
    }

    @Test
    void 获取限流器即异常归为不可用() {
        when(redisson.getRateLimiter(KEY)).thenThrow(new RedisException("redis down"));
        assertThat(client.tryAcquire(KEY, 1)).isEqualTo(RateLimiterClient.AcquireResult.UNAVAILABLE);
    }
}