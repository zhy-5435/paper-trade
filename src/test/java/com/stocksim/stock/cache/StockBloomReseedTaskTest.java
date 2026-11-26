package com.stocksim.stock.cache;

import com.stocksim.common.cache.CacheKeys;
import com.stocksim.common.cache.RedisCacheClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StockBloomReseedTaskTest {

    @Mock
    private RedisCacheClient cacheClient;
    @Mock
    private StockBloomSeeder seeder;
    @InjectMocks
    private StockBloomReseedTask task;

    @Test
    void 布隆健康时不做重建() {
        when(cacheClient.isBloomDegraded(CacheKeys.BLOOM_STOCK)).thenReturn(false);

        task.reseedIfDegraded();

        verify(seeder, never()).seed();
    }

    @Test
    void 降级时重建() {
        when(cacheClient.isBloomDegraded(CacheKeys.BLOOM_STOCK)).thenReturn(true);
        when(seeder.seed()).thenReturn(true);

        task.reseedIfDegraded();

        verify(seeder).seed();
    }

    @Test
    void 重建异常不传播() {
        when(cacheClient.isBloomDegraded(CacheKeys.BLOOM_STOCK)).thenReturn(true);
        when(seeder.seed()).thenThrow(new IllegalStateException("redis down"));

        task.reseedIfDegraded();

        verify(seeder).seed();
    }
}