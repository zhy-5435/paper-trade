package com.stocksim.common.ratelimit;

import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.alarm.AlertNotifier;
import com.stocksim.common.context.UserContext;
import com.stocksim.common.properties.RateLimitProperties;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RateLimitAspectTest {

    @Mock
    private RateLimiterClient rateLimiterClient;
    @Mock
    private AlertNotifier alertNotifier;
    @Mock
    private ProceedingJoinPoint pjp;
    @Mock
    private RateLimit rateLimit;

    private RateLimitProperties properties;
    private RateLimitAspect aspect;

    @BeforeEach
    void setUp() {
        properties = new RateLimitProperties();
        aspect = new RateLimitAspect(rateLimiterClient, properties, alertNotifier);
        UserContext.set(new UserContext.LoginUser(2L, "user01", 1));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void disabledProceedsWithoutAcquire() throws Throwable {
        properties.setEnabled(false);
        when(pjp.proceed()).thenReturn("ok");
        assertThat(aspect.around(pjp, rateLimit)).isEqualTo("ok");
        verify(rateLimiterClient, never()).tryAcquire(anyString(), anyInt());
    }

    @Test
    void nullUserProceedsWithoutAcquire() throws Throwable {
        UserContext.clear();
        when(pjp.proceed()).thenReturn("ok");
        assertThat(aspect.around(pjp, rateLimit)).isEqualTo("ok");
        verify(rateLimiterClient, never()).tryAcquire(anyString(), anyInt());
    }

    @Test
    void acquireSuccessProceedsAndSetsRateOnce() throws Throwable {
        when(rateLimit.type()).thenReturn(RateLimitType.ORDER);
        when(rateLimiterClient.setRate(anyString(), anyLong())).thenReturn(true);
        when(rateLimiterClient.tryAcquire("rl:ORDER:2", 1)).thenReturn(RateLimiterClient.AcquireResult.ACQUIRED);
        when(pjp.proceed()).thenReturn("ok");
        assertThat(aspect.around(pjp, rateLimit)).isEqualTo("ok");
        verify(rateLimiterClient).setRate("rl:ORDER:2", 5);
        // 同 key 第二次不再 setRate（本地 Set 记已初始化）
        assertThat(aspect.around(pjp, rateLimit)).isEqualTo("ok");
        verify(rateLimiterClient, times(1)).setRate("rl:ORDER:2", 5);
    }

    @Test
    void acquireFailureThrows1004() throws Throwable {
        when(rateLimit.type()).thenReturn(RateLimitType.QUOTE);
        when(rateLimiterClient.setRate(anyString(), anyLong())).thenReturn(true);
        when(rateLimiterClient.tryAcquire("rl:QUOTE:2", 1)).thenReturn(RateLimiterClient.AcquireResult.REJECTED);
        assertThatThrownBy(() -> aspect.around(pjp, rateLimit))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.RATE_LIMITED);
        verify(pjp, never()).proceed();
        verify(rateLimiterClient).setRate("rl:QUOTE:2", 20);
    }

    @Test
    void 限流器未初始化_重建速率后重试放行() throws Throwable {
        when(rateLimit.type()).thenReturn(RateLimitType.ORDER);
        when(rateLimiterClient.setRate(anyString(), anyLong())).thenReturn(true);
        when(rateLimiterClient.tryAcquire("rl:ORDER:2", 1))
                .thenReturn(RateLimiterClient.AcquireResult.NOT_INITIALIZED,
                        RateLimiterClient.AcquireResult.ACQUIRED);
        when(pjp.proceed()).thenReturn("ok");

        assertThat(aspect.around(pjp, rateLimit)).isEqualTo("ok");

        verify(rateLimiterClient, times(2)).setRate("rl:ORDER:2", 5);
        verify(rateLimiterClient, times(2)).tryAcquire("rl:ORDER:2", 1);
        verify(alertNotifier, never()).send(anyString(), anyString());
    }

    @Test
    void Redis不可用_降级本地兜底放行并告警() throws Throwable {
        when(rateLimit.type()).thenReturn(RateLimitType.ORDER);
        when(rateLimiterClient.setRate(anyString(), anyLong())).thenReturn(true);
        when(rateLimiterClient.tryAcquire("rl:ORDER:2", 1)).thenReturn(RateLimiterClient.AcquireResult.UNAVAILABLE);
        when(pjp.proceed()).thenReturn("ok");

        assertThat(aspect.around(pjp, rateLimit)).isEqualTo("ok");
        // 冷却期内第二次不再访问 Redis，本地兜底放行（同窗口计数未超 5/s）
        assertThat(aspect.around(pjp, rateLimit)).isEqualTo("ok");

        verify(rateLimiterClient, times(1)).tryAcquire("rl:ORDER:2", 1);
        verify(alertNotifier, times(1)).send(anyString(), anyString());
    }

    @Test
    void 未初始化重建后仍失败_冷却期内走本地兜底() throws Throwable {
        when(rateLimit.type()).thenReturn(RateLimitType.ORDER);
        when(rateLimiterClient.setRate(anyString(), anyLong())).thenReturn(true);
        when(rateLimiterClient.tryAcquire("rl:ORDER:2", 1))
                .thenReturn(RateLimiterClient.AcquireResult.NOT_INITIALIZED);
        when(pjp.proceed()).thenReturn("ok");

        assertThat(aspect.around(pjp, rateLimit)).isEqualTo("ok");
        assertThat(aspect.around(pjp, rateLimit)).isEqualTo("ok");

        verify(rateLimiterClient, times(2)).tryAcquire("rl:ORDER:2", 1);
        verify(alertNotifier, times(1)).send(anyString(), anyString());
    }

    @Test
    void Redis不可用且本地兜底超频_仍1004() throws Throwable {
        properties.setOrderPerSecond(0);
        when(rateLimit.type()).thenReturn(RateLimitType.ORDER);
        when(rateLimiterClient.setRate(anyString(), anyLong())).thenReturn(false);

        assertThatThrownBy(() -> aspect.around(pjp, rateLimit))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.RATE_LIMITED);
        verify(pjp, never()).proceed();
        verify(rateLimiterClient, never()).tryAcquire(anyString(), anyInt());
    }

    @Test
    void 速率写入失败_直接降级本地兜底() throws Throwable {
        when(rateLimit.type()).thenReturn(RateLimitType.ORDER);
        when(rateLimiterClient.setRate(anyString(), anyLong())).thenReturn(false);
        when(pjp.proceed()).thenReturn("ok");

        assertThat(aspect.around(pjp, rateLimit)).isEqualTo("ok");

        verify(rateLimiterClient, never()).tryAcquire(anyString(), anyInt());
        verify(alertNotifier).send(anyString(), anyString());
    }

    @Test
    void 批量下单按实际订单数占用许可() throws Throwable {
        when(rateLimit.type()).thenReturn(RateLimitType.ORDER);
        when(rateLimiterClient.setRate(anyString(), anyLong())).thenReturn(true);
        when(rateLimiterClient.tryAcquire("rl:ORDER:2", 12))
                .thenReturn(RateLimiterClient.AcquireResult.ACQUIRED);
        when(pjp.getArgs()).thenReturn(new Object[]{(RateLimitCost) () -> 12});
        when(pjp.proceed()).thenReturn("ok");

        assertThat(aspect.around(pjp, rateLimit)).isEqualTo("ok");

        verify(rateLimiterClient).tryAcquire("rl:ORDER:2", 12);
    }

    @Test
    void concurrentFirstUseInitializesBeforeAcquire() throws Throwable {
        when(rateLimit.type()).thenReturn(RateLimitType.ORDER);
        AtomicBoolean initialized = new AtomicBoolean(false);
        CountDownLatch setRateStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            setRateStarted.countDown();
            release.await();
            initialized.set(true);
            return true;
        }).when(rateLimiterClient).setRate(anyString(), anyLong());
        when(rateLimiterClient.tryAcquire(anyString(), anyInt())).thenAnswer(inv -> {
            if (!initialized.get()) {
                throw new IllegalStateException("RateLimiter is not initialized");
            }
            return RateLimiterClient.AcquireResult.ACQUIRED;
        });
        when(pjp.proceed()).thenReturn("ok");

        int n = 8;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                UserContext.set(new UserContext.LoginUser(2L, "user01", 1));
                try {
                    start.await();
                    return aspect.around(pjp, rateLimit);
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                } finally {
                    UserContext.clear();
                }
            }));
        }
        start.countDown();
        boolean initializeStarted = setRateStarted.await(5, TimeUnit.SECONDS);
        release.countDown();
        try {
            assertThat(initializeStarted).as("首次 setRate 应在 5 秒内开始").isTrue();
            for (Future<Object> f : futures) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isEqualTo("ok");
            }
        } catch (java.util.concurrent.ExecutionException e) {
            throw new AssertionError("并发请求异常", e.getCause());
        } finally {
            pool.shutdownNow();
        }
        verify(rateLimiterClient, times(1)).setRate("rl:ORDER:2", 5);
    }
}