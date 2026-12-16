package com.stocksim.stock.service.impl;

import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.cache.RedisCacheClient;
import com.stocksim.common.properties.CacheProperties;
import com.stocksim.common.properties.QuoteProperties;
import com.stocksim.common.properties.TradeProperties;
import com.stocksim.stock.cache.AuthoritativeQuoteCache;
import com.stocksim.stock.cache.QuoteReadCache;
import com.stocksim.stock.mapper.StockInfoMapper;
import com.stocksim.stock.mapper.StockQuoteMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class QuoteServiceImplAccumulateTest {

    private static final String CODE = "600000";

    @Mock
    private StockInfoMapper stockInfoMapper;
    @Mock
    private StockQuoteMapper stockQuoteMapper;
    @Mock
    private RedisCacheClient cacheClient;
    @Mock
    private ApplicationEventPublisher eventPublisher;

    private QuoteServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new QuoteServiceImpl(stockInfoMapper, stockQuoteMapper,
                new QuoteProperties(), new TradeProperties(), cacheClient, new CacheProperties(),
                new AuthoritativeQuoteCache(), new QuoteReadCache(new QuoteProperties()), eventPublisher);
    }

    @Test
    void 累加走原子SQL不动version() {
        // QUT-01：成交事实不参与 version CAS，刷新/日切撞行也不会让 T2' 回滚
        when(stockQuoteMapper.accumulateDeal(CODE, 100, new BigDecimal("990.00"))).thenReturn(1);

        service.accumulateDeal(CODE, 100, new BigDecimal("990.00"));

        verify(stockQuoteMapper).accumulateDeal(CODE, 100, new BigDecimal("990.00"));
        verify(cacheClient).delete(com.stocksim.common.cache.CacheKeys.quote(CODE));
        verify(eventPublisher).publishEvent(new com.stocksim.stock.event.QuoteChangedEvent(CODE));
        verifyNoMoreInteractions(stockQuoteMapper);
        verifyNoInteractions(stockInfoMapper);
    }

    @Test
    void 累加行情缺失抛1001() {
        when(stockQuoteMapper.accumulateDeal(any(), anyLong(), any(BigDecimal.class))).thenReturn(0);

        assertThatThrownBy(() -> service.accumulateDeal(CODE, 100, new BigDecimal("990.00")))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PARAM_ERROR);
    }
}