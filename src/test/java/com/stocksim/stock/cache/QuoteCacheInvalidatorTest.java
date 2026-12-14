package com.stocksim.stock.cache;

import com.stocksim.common.properties.QuoteProperties;
import com.stocksim.stock.dto.QuoteResponse;
import com.stocksim.stock.event.QuoteChangedEvent;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class QuoteCacheInvalidatorTest {

    private static QuoteResponse quote(String code) {
        return new QuoteResponse(code, LocalDate.of(2026, 11, 16), new BigDecimal("10.00"),
                BigDecimal.ZERO, new BigDecimal("10.00"), null, null,
                new BigDecimal("11.00"), new BigDecimal("9.00"), 0L, BigDecimal.ZERO,
                BigDecimal.ZERO, LocalDateTime.now());
    }

    @Test
    void 单只失效后miss回源() {
        AuthoritativeQuoteCache cache = new AuthoritativeQuoteCache();
        QuoteReadCache readCache = new QuoteReadCache(new QuoteProperties());
        cache.put(quote("600000"));
        cache.put(quote("000001"));
        readCache.putAll(java.util.List.of(quote("600000"), quote("000001")));
        QuoteCacheInvalidator invalidator = new QuoteCacheInvalidator(cache, readCache);

        invalidator.onQuoteChanged(new QuoteChangedEvent("600000"));

        assertThat(cache.get("600000")).isNull();
        assertThat(cache.get("000001")).isNotNull();
        assertThat(readCache.get("600000")).isNull();
        assertThat(readCache.get("000001")).isNotNull();
    }

    @Test
    void 日切全量失效() {
        AuthoritativeQuoteCache cache = new AuthoritativeQuoteCache();
        QuoteReadCache readCache = new QuoteReadCache(new QuoteProperties());
        cache.put(quote("600000"));
        cache.put(quote("000001"));
        readCache.putAll(java.util.List.of(quote("600000"), quote("000001")));
        QuoteCacheInvalidator invalidator = new QuoteCacheInvalidator(cache, readCache);

        invalidator.onQuoteChanged(QuoteChangedEvent.all());

        assertThat(cache.size()).isZero();
        assertThat(readCache.size()).isZero();
    }
}
