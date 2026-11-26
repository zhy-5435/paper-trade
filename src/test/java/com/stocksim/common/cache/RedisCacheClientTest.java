package com.stocksim.common.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisCacheClientTest {

    @Mock
    private RedissonClient redisson;

    @Test
    @SuppressWarnings("unchecked")
    void get返回缓存值() {
        RedisCacheClient client = new RedisCacheClient(redisson);
        RBucket<Object> bucket = mock(RBucket.class);
        when(redisson.getBucket(anyString(), any())).thenReturn(bucket);
        when(bucket.get()).thenReturn("cached");
        assertThat(client.get("k", String.class)).isEqualTo("cached");
    }

    @Test
    @SuppressWarnings("unchecked")
    void get故障降级返回null回源() {
        RedisCacheClient client = new RedisCacheClient(redisson);
        RBucket<Object> bucket = mock(RBucket.class);
        when(redisson.getBucket(anyString(), any())).thenReturn(bucket);
        when(bucket.get()).thenThrow(new RedisException("redis down"));
        assertThat(client.get("k", String.class)).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void 布隆明确判无返回true() {
        RedisCacheClient client = new RedisCacheClient(redisson);
        RBloomFilter<String> filter = mock(RBloomFilter.class);
        doReturn(filter).when(redisson).getBloomFilter(anyString(), any());
        when(filter.isExists()).thenReturn(true);
        when(filter.contains(RedisCacheClient.BLOOM_PROBE)).thenReturn(true);
        when(filter.contains("600000")).thenReturn(false);
        assertThat(client.bloomDefinitelyAbsent(CacheKeys.BLOOM_STOCK, "600000")).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void 布隆可能存在返回false() {
        RedisCacheClient client = new RedisCacheClient(redisson);
        RBloomFilter<String> filter = mock(RBloomFilter.class);
        doReturn(filter).when(redisson).getBloomFilter(anyString(), any());
        when(filter.isExists()).thenReturn(true);
        when(filter.contains(RedisCacheClient.BLOOM_PROBE)).thenReturn(true);
        when(filter.contains("600000")).thenReturn(true);
        assertThat(client.bloomDefinitelyAbsent(CacheKeys.BLOOM_STOCK, "600000")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void 布隆未初始化按不确定返回false() {
        RedisCacheClient client = new RedisCacheClient(redisson);
        RBloomFilter<String> filter = mock(RBloomFilter.class);
        doReturn(filter).when(redisson).getBloomFilter(anyString(), any());
        when(filter.isExists()).thenReturn(false);
        assertThat(client.bloomDefinitelyAbsent(CacheKeys.BLOOM_STOCK, "600000")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void 布隆故障按不确定返回false() {
        RedisCacheClient client = new RedisCacheClient(redisson);
        RBloomFilter<String> filter = mock(RBloomFilter.class);
        doReturn(filter).when(redisson).getBloomFilter(anyString(), any());
        when(filter.isExists()).thenThrow(new RedisException("redis down"));
        assertThat(client.bloomDefinitelyAbsent(CacheKeys.BLOOM_STOCK, "600000")).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void 布隆加入失败标记降级_判无不再查布隆() {
        RedisCacheClient client = new RedisCacheClient(redisson);
        RBloomFilter<String> filter = mock(RBloomFilter.class);
        doReturn(filter).when(redisson).getBloomFilter(anyString(), any());
        when(filter.add("600001")).thenThrow(new RedisException("redis down"));

        assertThat(client.bloomAdd(CacheKeys.BLOOM_STOCK, "600001")).isFalse();
        assertThat(client.isBloomDegraded(CacheKeys.BLOOM_STOCK)).isTrue();
        assertThat(client.bloomDefinitelyAbsent(CacheKeys.BLOOM_STOCK, "999999")).isFalse();
        verify(filter, never()).contains(anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void 过滤器丢失自动降级且不重复查询() {
        RedisCacheClient client = new RedisCacheClient(redisson);
        RBloomFilter<String> filter = mock(RBloomFilter.class);
        doReturn(filter).when(redisson).getBloomFilter(anyString(), any());
        when(filter.isExists()).thenReturn(false);

        assertThat(client.bloomDefinitelyAbsent(CacheKeys.BLOOM_STOCK, "600000")).isFalse();
        assertThat(client.isBloomDegraded(CacheKeys.BLOOM_STOCK)).isTrue();
        assertThat(client.bloomDefinitelyAbsent(CacheKeys.BLOOM_STOCK, "600000")).isFalse();
        verify(filter, times(1)).isExists();
    }

    @Test
    @SuppressWarnings("unchecked")
    void 重建期间无新失败才恢复终审() {
        RedisCacheClient client = new RedisCacheClient(redisson);
        RBloomFilter<String> filter = mock(RBloomFilter.class);
        doReturn(filter).when(redisson).getBloomFilter(anyString(), any());
        when(filter.add("600001")).thenThrow(new RedisException("redis down"));
        when(filter.isExists()).thenReturn(true);
        when(filter.contains(RedisCacheClient.BLOOM_PROBE)).thenReturn(true);
        when(filter.contains("999999")).thenReturn(false);

        long startVersion = client.bloomFailureVersion();
        client.bloomAdd(CacheKeys.BLOOM_STOCK, "600001");
        assertThat(client.isBloomDegraded(CacheKeys.BLOOM_STOCK)).isTrue();

        // 重建期间发生了失败：旧版本号不得恢复终审
        assertThat(client.markBloomHealthyIfUnchanged(CacheKeys.BLOOM_STOCK, startVersion)).isFalse();
        assertThat(client.isBloomDegraded(CacheKeys.BLOOM_STOCK)).isTrue();

        // 用最新版本号重建成功：恢复终审
        assertThat(client.markBloomHealthyIfUnchanged(CacheKeys.BLOOM_STOCK,
                client.bloomFailureVersion())).isTrue();
        assertThat(client.isBloomDegraded(CacheKeys.BLOOM_STOCK)).isFalse();
        assertThat(client.bloomDefinitelyAbsent(CacheKeys.BLOOM_STOCK, "999999")).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void 哨兵缺失视为内容丢失_立即降级不判无() {
        RedisCacheClient client = new RedisCacheClient(redisson);
        RBloomFilter<String> filter = mock(RBloomFilter.class);
        doReturn(filter).when(redisson).getBloomFilter(anyString(), any());
        when(filter.isExists()).thenReturn(true);
        when(filter.contains(RedisCacheClient.BLOOM_PROBE)).thenReturn(false);

        // config 仍在但位图被淘汰：直接判无会误拒真实股票，必须降级回源
        assertThat(client.bloomDefinitelyAbsent(CacheKeys.BLOOM_STOCK, "600000")).isFalse();
        assertThat(client.isBloomDegraded(CacheKeys.BLOOM_STOCK)).isTrue();
        verify(filter, never()).contains("600000");
    }

    @Test
    @SuppressWarnings("unchecked")
    void 布隆初始化失败标记降级() {
        RedisCacheClient client = new RedisCacheClient(redisson);
        RBloomFilter<String> filter = mock(RBloomFilter.class);
        doReturn(filter).when(redisson).getBloomFilter(anyString(), any());
        doThrow(new RedisException("redis down")).when(filter).tryInit(anyLong(), anyDouble());

        assertThat(client.initBloom(CacheKeys.BLOOM_STOCK, 10000, 0.01)).isFalse();
        assertThat(client.isBloomDegraded(CacheKeys.BLOOM_STOCK)).isTrue();
    }
}