package com.stocksim.stock.cache;

import com.stocksim.common.properties.StockProperties;
import com.stocksim.stock.dto.StockResponse;
import com.stocksim.stock.entity.StockInfo;
import com.stocksim.stock.mapper.StockInfoMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StockLocalCacheTest {

    private static final String CODE = "600000";

    @Mock
    private StockInfoMapper stockInfoMapper;

    private StockLocalCache cache;

    @BeforeEach
    void setUp() {
        cache = new StockLocalCache(stockInfoMapper, new StockProperties());
    }

    private StockInfo stock(String code) {
        StockInfo s = new StockInfo();
        s.setId(1L);
        s.setStockCode(code);
        s.setStockName("浦发银行");
        s.setMarket(1);
        s.setBoardType(1);
        s.setIssuePrice(new BigDecimal("10.00"));
        s.setPriceLimitRatio(new BigDecimal("0.10"));
        s.setLotSize(100);
        s.setListDate(LocalDate.of(2020, 1, 1));
        s.setStatus(1);
        return s;
    }

    @Test
    void miss回源DB后命中不再回源() {
        when(stockInfoMapper.selectOne(any())).thenReturn(stock(CODE));

        StockResponse first = cache.get(CODE);
        StockResponse second = cache.get(CODE);

        assertThat(first.stockCode()).isEqualTo(CODE);
        assertThat(second).isSameAs(first);
        verify(stockInfoMapper, times(1)).selectOne(any());
    }

    @Test
    void 不存在返回null不缓存() {
        when(stockInfoMapper.selectOne(any())).thenReturn(null);

        assertThat(cache.get("999999")).isNull();
        assertThat(cache.size()).isZero();
    }

    @Test
    void 失效后重新回源() {
        when(stockInfoMapper.selectOne(any())).thenReturn(stock(CODE));
        cache.get(CODE);

        cache.invalidate(CODE);
        cache.get(CODE);

        verify(stockInfoMapper, times(2)).selectOne(any());
    }

    @Test
    void 预加载全量后直接命中() {
        when(stockInfoMapper.selectList(any())).thenReturn(List.of(stock(CODE), stock("000001")));

        cache.preload();

        assertThat(cache.size()).isEqualTo(2);
        assertThat(cache.get(CODE).stockCode()).isEqualTo(CODE);
        verify(stockInfoMapper, times(1)).selectList(any());
        verify(stockInfoMapper, times(0)).selectOne(any());
    }
}
