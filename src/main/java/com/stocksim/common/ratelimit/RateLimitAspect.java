package com.stocksim.common.ratelimit;

import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.alarm.AlertNotifier;
import com.stocksim.common.context.UserContext;
import com.stocksim.common.properties.RateLimitProperties;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 限流切面（Q8）：key=rl:{type}:{userId}，按用户维度 RateType.OVERALL。
 * 速率持久化在 Redis，每个 key 启动后首次使用时 setRate 覆盖写入（trySetRate 不更新已存在速率，R16），
 * 本地 Map 记已初始化；改阈值重启后首次使用即覆盖生效。tryAcquire 0 等待失败 → 1004。
 * 降级（INF-01）：限流器未初始化（Redis 重启丢 key）→ 清除本地标记 + setRate 重建后重试；
 * Redis 不可用 → 短暂冷却避免每请求都打超时，退化为本机固定窗口兜底限流（仍防冲击），并节流告警。
 */
@Aspect
@Component
public class RateLimitAspect {

    private static final Logger log = LoggerFactory.getLogger(RateLimitAspect.class);
    private static final long DEGRADE_ALERT_INTERVAL_MS = 60_000;
    private static final long REDIS_RETRY_COOLDOWN_MS = 5_000;

    private final RateLimiterClient rateLimiterClient;
    private final RateLimitProperties properties;
    private final AlertNotifier alertNotifier;
    private final ConcurrentHashMap<String, Boolean> initializedKeys = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LocalWindow> localWindows = new ConcurrentHashMap<>();
    private final AtomicLong lastDegradeAlertAt = new AtomicLong(0);
    private volatile long redisRetryAfterMs;

    public RateLimitAspect(RateLimiterClient rateLimiterClient, RateLimitProperties properties,
                           AlertNotifier alertNotifier) {
        this.rateLimiterClient = rateLimiterClient;
        this.properties = properties;
        this.alertNotifier = alertNotifier;
    }

    @Around("@annotation(rateLimit)")
    public Object around(ProceedingJoinPoint pjp, RateLimit rateLimit) throws Throwable {
        if (!properties.isEnabled()) {
            return pjp.proceed();
        }
        Long userId = UserContext.userId();
        if (userId == null) {
            return pjp.proceed();
        }
        RateLimitType type = rateLimit.type();
        String key = "rl:" + type.name() + ":" + userId;
        long rate = type == RateLimitType.ORDER
                ? properties.getOrderPerSecond() : properties.getQuotePerSecond();
        int permits = permits(pjp.getArgs());
        if (!ensureRate(key, rate)) {
            return degrade(key, rate, permits, pjp);
        }
        RateLimiterClient.AcquireResult result = rateLimiterClient.tryAcquire(key, permits);
        if (result == RateLimiterClient.AcquireResult.ACQUIRED) {
            return pjp.proceed();
        }
        if (result == RateLimiterClient.AcquireResult.REJECTED) {
            throw new BizException(ErrorCode.RATE_LIMITED);
        }
        if (result == RateLimiterClient.AcquireResult.NOT_INITIALIZED) {
            // Redis 重启丢 key：本地标记失效，重建速率后重试一次
            initializedKeys.remove(key);
            if (ensureRate(key, rate)) {
                result = rateLimiterClient.tryAcquire(key, permits);
                if (result == RateLimiterClient.AcquireResult.ACQUIRED) {
                    return pjp.proceed();
                }
                if (result == RateLimiterClient.AcquireResult.REJECTED) {
                    throw new BizException(ErrorCode.RATE_LIMITED);
                }
            }
        } else {
            // Redis 不可用：冷却期内不再逐请求打超时，直接走本机兜底
            redisRetryAfterMs = System.currentTimeMillis() + REDIS_RETRY_COOLDOWN_MS;
        }
        return degrade(key, rate, permits, pjp);
    }

    private static int permits(Object[] args) {
        if (args == null) {
            return 1;
        }
        for (Object arg : args) {
            if (arg instanceof RateLimitCost cost) {
                return Math.max(1, cost.rateLimitCost());
            }
        }
        return 1;
    }

    /** computeIfAbsent 原子初始化：setRate 完成前同 key 并发线程阻塞，避免 tryAcquire 命中未初始化限流器 */
    private boolean ensureRate(String key, long rate) {
        if (System.currentTimeMillis() < redisRetryAfterMs) {
            return false;
        }
        Boolean ready = initializedKeys.computeIfAbsent(key,
                k -> rateLimiterClient.setRate(k, rate) ? Boolean.TRUE : null);
        if (ready == null) {
            redisRetryAfterMs = System.currentTimeMillis() + REDIS_RETRY_COOLDOWN_MS;
            return false;
        }
        return true;
    }

    private Object degrade(String key, long rate, int permits, ProceedingJoinPoint pjp) throws Throwable {
        alertDegraded(key, rate);
        if (localTryAcquire(key, rate, permits)) {
            return pjp.proceed();
        }
        throw new BizException(ErrorCode.RATE_LIMITED);
    }

    private void alertDegraded(String key, long rate) {
        long now = System.currentTimeMillis();
        long last = lastDegradeAlertAt.get();
        if (now - last < DEGRADE_ALERT_INTERVAL_MS || !lastDegradeAlertAt.compareAndSet(last, now)) {
            return;
        }
        log.warn("限流降级：Redis 限流不可用，退化为本机兜底限流, key={}, rate={}/s", key, rate);
        alertNotifier.send("限流降级", "Redis 限流不可用，已退化为本机兜底限流: " + key + " " + rate + "/s");
    }

    /** 本机固定窗口兜底：Redis 故障期间仍按同一阈值拦截本实例流量 */
    private boolean localTryAcquire(String key, long rate, int permits) {
        long second = System.currentTimeMillis() / 1000;
        boolean[] allowed = {false};
        localWindows.compute(key, (k, window) -> {
            LocalWindow current = window == null || window.second != second
                    ? new LocalWindow(second) : window;
            if (current.count + permits <= rate) {
                current.count += permits;
                allowed[0] = true;
            }
            return current;
        });
        return allowed[0];
    }

    private static final class LocalWindow {
        private final long second;
        private long count;

        private LocalWindow(long second) {
            this.second = second;
        }
    }
}