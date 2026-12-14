package com.stocksim.common.ratelimit;

import org.redisson.api.RRateLimiter;
import org.redisson.api.RateIntervalUnit;
import org.redisson.api.RateType;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 限流封装：Redisson RRateLimiter 收敛于此，业务侧无 Redisson API（02§八）。
 * 速率持久化在 Redis，须用 setRate 覆盖（trySetRate 不更新已存在速率，R16）。
 * 故障不向上抛（INF-01）：区分「限流器未初始化」（Redis 重启丢 key，可重建自愈）与「Redis 不可用」（降级），
 * 由切面决定重建重试或本地兜底。
 */
@Component
public class RateLimiterClient {

    private static final Logger log = LoggerFactory.getLogger(RateLimiterClient.class);

    public enum AcquireResult {
        /** 放行 */
        ACQUIRED,
        /** 超频拒绝 */
        REJECTED,
        /** 限流器未初始化（key 丢失），可 setRate 后重试 */
        NOT_INITIALIZED,
        /** Redis 故障，限流不可用 */
        UNAVAILABLE
    }

    private final RedissonClient redisson;

    public RateLimiterClient(RedissonClient redisson) {
        this.redisson = redisson;
    }

    /** @return false 表示 Redis 不可用，限流退化为本地兜底 */
    public boolean setRate(String key, long ratePerSecond) {
        try {
            RRateLimiter limiter = redisson.getRateLimiter(key);
            limiter.setRate(RateType.OVERALL, ratePerSecond, 1, RateIntervalUnit.SECONDS);
            return true;
        } catch (RuntimeException e) {
            log.warn("限流速率写入失败, key={}", key, e);
            return false;
        }
    }

    public AcquireResult tryAcquire(String key) {
        return tryAcquire(key, 1);
    }

    public AcquireResult tryAcquire(String key, int permits) {
        try {
            return redisson.getRateLimiter(key).tryAcquire(permits) ? AcquireResult.ACQUIRED : AcquireResult.REJECTED;
        } catch (RuntimeException e) {
            // Redisson 对未初始化限流器由 Lua 断言抛 RedisException("RateLimiter is not initialized")，
            // 不能只按异常类型判断，否则丢 key 会被误判为 Redis 故障而永久降级（INF-01 实测修正）
            if (isNotInitialized(e)) {
                log.debug("限流器未初始化，待重建, key={}", key);
                return AcquireResult.NOT_INITIALIZED;
            }
            log.warn("限流查询失败，进入降级, key={}", key, e);
            return AcquireResult.UNAVAILABLE;
        }
    }

    private static boolean isNotInitialized(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof IllegalStateException) {
                return true;
            }
            String message = t.getMessage();
            if (message != null && message.contains("RateLimiter is not initialized")) {
                return true;
            }
        }
        return false;
    }
}