package com.stocksim.stock.cache;

import com.stocksim.stock.dto.QuoteResponse;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 进程内权威行情缓存（N3 Q7）：只在下单校验读取，miss 回源 DB。
 * 涨跌停价与 trade_date 仅通过刷新/日切/管理端改价变化，由 {@code QuoteChangedEvent} 失效。
 */
@Component
public class AuthoritativeQuoteCache {

    private final ConcurrentHashMap<String, QuoteResponse> quotes = new ConcurrentHashMap<>();

    public QuoteResponse get(String stockCode) {
        return quotes.get(stockCode);
    }

    public void put(QuoteResponse quote) {
        quotes.put(quote.stockCode(), quote);
    }

    public void putAll(Collection<QuoteResponse> all) {
        all.forEach(this::put);
    }

    public void invalidate(String stockCode) {
        quotes.remove(stockCode);
    }

    public void invalidateAll() {
        quotes.clear();
    }

    public int size() {
        return quotes.size();
    }
}
