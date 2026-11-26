package com.stocksim.stock.cache;

import com.stocksim.common.cache.CacheKeys;
import com.stocksim.common.cache.RedisCacheClient;
import com.stocksim.common.properties.CacheProperties;
import com.stocksim.stock.entity.StockInfo;
import com.stocksim.stock.mapper.StockInfoMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StockBloomSeederTest {

    @Mock
    private RedisCacheClient cacheClient;
    @Mock
    private StockInfoMapper stockInfoMapper;

    private StockBloomSeeder seeder;

    @BeforeEach
    void setUp() {
        seeder = new StockBloomSeeder(cacheClient, new CacheProperties(), stockInfoMapper);
    }

    private StockInfo stock(String code) {
        StockInfo s = new StockInfo();
        s.setStockCode(code);
        return s;
    }

    @Test
    void 装入完整才恢复终审() {
        when(cacheClient.initBloom(anyString(), anyLong(), org.mockito.ArgumentMatchers.anyDouble())).thenReturn(true);
        when(stockInfoMapper.selectList(null)).thenReturn(List.of(stock("600000"), stock("600001")));
        when(cacheClient.bloomAdd(anyString(), anyString())).thenReturn(true);
        when(cacheClient.bloomFailureVersion()).thenReturn(7L);
        when(cacheClient.markBloomHealthyIfUnchanged(CacheKeys.BLOOM_STOCK, 7L)).thenReturn(true);

        assertThat(seeder.seed()).isTrue();

        verify(cacheClient).bloomAdd(CacheKeys.BLOOM_STOCK, RedisCacheClient.BLOOM_PROBE);
        verify(cacheClient).bloomAdd(CacheKeys.BLOOM_STOCK, "600000");
        verify(cacheClient).bloomAdd(CacheKeys.BLOOM_STOCK, "600001");
        verify(cacheClient).markBloomHealthyIfUnchanged(CacheKeys.BLOOM_STOCK, 7L);
    }

    @Test
    void 重建期间新失败_保持降级() {
        when(cacheClient.initBloom(anyString(), anyLong(), org.mockito.ArgumentMatchers.anyDouble())).thenReturn(true);
        when(stockInfoMapper.selectList(null)).thenReturn(List.of(stock("600000")));
        when(cacheClient.bloomAdd(anyString(), anyString())).thenReturn(true);
        when(cacheClient.bloomFailureVersion()).thenReturn(1L);
        when(cacheClient.markBloomHealthyIfUnchanged(CacheKeys.BLOOM_STOCK, 1L)).thenReturn(false);

        assertThat(seeder.seed()).isFalse();
    }

    @Test
    void 任一装入失败保持降级不恢复终审() {
        when(cacheClient.initBloom(anyString(), anyLong(), org.mockito.ArgumentMatchers.anyDouble())).thenReturn(true);
        when(stockInfoMapper.selectList(null)).thenReturn(List.of(stock("600000"), stock("600001")));
        when(cacheClient.bloomAdd(CacheKeys.BLOOM_STOCK, RedisCacheClient.BLOOM_PROBE)).thenReturn(true);
        when(cacheClient.bloomAdd(CacheKeys.BLOOM_STOCK, "600000")).thenReturn(true);
        when(cacheClient.bloomAdd(CacheKeys.BLOOM_STOCK, "600001")).thenReturn(false);

        assertThat(seeder.seed()).isFalse();

        verify(cacheClient, never()).markBloomHealthyIfUnchanged(anyString(), anyLong());
    }

    @Test
    void 哨兵装入失败保持降级() {
        when(cacheClient.initBloom(anyString(), anyLong(), org.mockito.ArgumentMatchers.anyDouble())).thenReturn(true);
        when(stockInfoMapper.selectList(null)).thenReturn(List.of(stock("600000")));
        when(cacheClient.bloomAdd(CacheKeys.BLOOM_STOCK, RedisCacheClient.BLOOM_PROBE)).thenReturn(false);

        assertThat(seeder.seed()).isFalse();

        verify(cacheClient, never()).markBloomHealthyIfUnchanged(anyString(), anyLong());
        verify(cacheClient, never()).bloomAdd(anyString(), eq("600000"));
    }

    @Test
    void 初始化失败不查库不恢复终审() {
        when(cacheClient.initBloom(anyString(), anyLong(), org.mockito.ArgumentMatchers.anyDouble())).thenReturn(false);

        assertThat(seeder.seed()).isFalse();

        verifyNoInteractions(stockInfoMapper);
        verify(cacheClient, never()).markBloomHealthyIfUnchanged(anyString(), anyLong());
        verify(cacheClient, never()).bloomAdd(anyString(), anyString());
    }
}