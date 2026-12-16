package com.stocksim.common.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import jakarta.annotation.PreDestroy;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Redis 缓存/布隆封装：Redisson 收敛于此，业务侧无 Redisson API（02§八）。
 * 读路径降级安全——Redis 故障时 get 返回 null（回源 DB）、布隆按「不确定」放行（Q1/R5）；
 * 写/删/布隆加入失败仅告警忽略，不影响业务。MySQL 始终为权威。
 * 布隆信任契约（CAC-01）：全量装入成功才敢把「判无」当终审；任一装入/初始化失败或 Redis 丢失过滤器即标记降级，
 * 「判无」一律回源 DB，由定时重建（StockBloomSeeder）自愈后恢复终审。
 */
@Component
public class RedisCacheClient {

    /** 布隆哨兵：每次全量装入写入；查询前先验哨兵，位图内容被淘汰/部分丢失可立即察觉（CAC-01） */
    public static final String BLOOM_PROBE = "__stocksim_bloom_probe__";

    private static final Logger log = LoggerFactory.getLogger(RedisCacheClient.class);

    private final RedissonClient redisson;
    private final ObjectMapper cacheMapper = createCacheMapper();
    private final ConcurrentMap<Class<?>, TypedJsonCodec> codecs = new ConcurrentHashMap<>();
    private final Set<String> degradedBlooms = ConcurrentHashMap.newKeySet();
    private final AtomicLong bloomFailureVersion = new AtomicLong();
    private final ScheduledExecutorService delayedEvictScheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "cache-delayed-evict");
                t.setDaemon(true);
                return t;
            });

    public RedisCacheClient(RedissonClient redisson) {
        this.redisson = redisson;
    }

    private static ObjectMapper createCacheMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.registerModule(new ParameterNamesModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return mapper;
    }

    private TypedJsonCodec codecFor(Class<?> type) {
        return codecs.computeIfAbsent(type, t -> new TypedJsonCodec(t, cacheMapper));
    }

    public <T> T get(String key, Class<T> type) {
        try {
            RBucket<T> bucket = redisson.getBucket(key, codecFor(type));
            return bucket.get();
        } catch (RuntimeException e) {
            log.warn("缓存读失败，回源 DB, key={}", key, e);
            return null;
        }
    }

    public void set(String key, Object value, long ttlMs) {
        if (value == null) {
            return;
        }
        try {
            RBucket<Object> bucket = redisson.getBucket(key, codecFor(value.getClass()));
            bucket.set(value, ttlMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            log.warn("缓存写失败，忽略, key={}", key, e);
        }
    }

    public void delete(String key) {
        try {
            redisson.getBucket(key).delete();
        } catch (RuntimeException e) {
            log.warn("缓存删失败，忽略, key={}", key, e);
        }
    }

    public void deleteByPattern(String pattern) {
        try {
            redisson.getKeys().deleteByPattern(pattern);
        } catch (RuntimeException e) {
            log.warn("缓存批量删失败，忽略, pattern={}", pattern, e);
        }
    }

    /** 管理端变更失效：立即删 + 延迟二次删，防读写并发回填旧值（Q1，停牌状态陈旧会让撮合交易停牌股） */
    public void evictDelayedDouble(String key, long delayMs) {
        delete(key);
        try {
            delayedEvictScheduler.schedule(() -> delete(key), delayMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            log.warn("延迟二次删调度失败, key={}", key, e);
        }
    }

    public boolean initBloom(String key, long expectedInsertions, double falseProbability) {
        try {
            RBloomFilter<String> filter = redisson.getBloomFilter(key, StringCodec.INSTANCE);
            filter.tryInit(expectedInsertions, falseProbability);
            return true;
        } catch (RuntimeException e) {
            markDegraded(key);
            log.warn("布隆初始化失败，降级回源 DB, key={}", key, e);
            return false;
        }
    }

    /** 明确判无才返回 true；布隆降级中/未初始化/Redis 异常一律按「不确定」返回 false，由调用方回源 DB（Q1/CAC-01） */
    public boolean bloomDefinitelyAbsent(String key, String element) {
        if (degradedBlooms.contains(key)) {
            return false;
        }
        try {
            RBloomFilter<String> filter = redisson.getBloomFilter(key, StringCodec.INSTANCE);
            if (!filter.isExists()) {
                markDegraded(key);
                log.warn("布隆过滤器丢失，降级回源 DB 等待重建, key={}", key);
                return false;
            }
            if (!filter.contains(BLOOM_PROBE)) {
                markDegraded(key);
                log.warn("布隆哨兵缺失（位图内容丢失），降级回源 DB 等待重建, key={}", key);
                return false;
            }
            return !filter.contains(element);
        } catch (RuntimeException e) {
            markDegraded(key);
            log.warn("布隆查询失败，降级回源 DB, key={}", key, e);
            return false;
        }
    }

    /** @return false 表示未装入，布隆进入降级（不能把后续「判无」当终审） */
    public boolean bloomAdd(String key, String element) {
        try {
            RBloomFilter<String> filter = redisson.getBloomFilter(key, StringCodec.INSTANCE);
            filter.add(element);
            return true;
        } catch (RuntimeException e) {
            markDegraded(key);
            log.warn("布隆加入失败，降级回源 DB 等待重建, key={}, element={}", key, element, e);
            return false;
        }
    }

    /** 重建开始时的失败版本号；重建结束须带此值尝试恢复终审，期间有新失败则拒绝恢复 */
    public long bloomFailureVersion() {
        return bloomFailureVersion.get();
    }

    /** @return false 表示重建期间有新失败（覆盖不完整），保持降级等下一轮 */
    public synchronized boolean markBloomHealthyIfUnchanged(String key, long expectedVersion) {
        if (bloomFailureVersion.get() != expectedVersion) {
            return false;
        }
        degradedBlooms.remove(key);
        return true;
    }

    public boolean isBloomDegraded(String key) {
        return degradedBlooms.contains(key);
    }

    private synchronized void markDegraded(String key) {
        degradedBlooms.add(key);
        bloomFailureVersion.incrementAndGet();
    }

    @PreDestroy
    public void shutdown() {
        delayedEvictScheduler.shutdownNow();
    }
}