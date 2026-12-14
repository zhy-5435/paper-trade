package com.stocksim.stock.cache;

import com.stocksim.common.properties.QuoteProperties;
import com.stocksim.stock.dto.QuoteResponse;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 批量行情短 TTL 本地读缓存（A4）：只缓存整行行情快照，miss 的代码合并一次 DB IN 查询。
 * TTL 默认 1s，不高于现有 Redis 行情 TTL；行情刷新/改价/日切通过 QuoteChangedEvent 立即失效。
 */
@Component
public class QuoteReadCache {

    private final QuoteProperties properties;
    private final ConcurrentHashMap<String, Entry> cache = new ConcurrentHashMap<>();

    public QuoteReadCache(QuoteProperties properties) {
        this.properties = properties;
    }

    public QuoteResponse get(String stockCode) {
        Entry entry = cache.get(stockCode);
        if (entry == null) {
            return null;
        }
        if (entry.expiresAt <= System.currentTimeMillis()) {
            cache.remove(stockCode, entry);
            return null;
        }
        return entry.response;
    }

    public void putAll(Collection<QuoteResponse> quotes) {
        if (!properties.getLocalReadCache().isEnabled()) {
            return;
        }
        if (cache.size() + quotes.size() > properties.getLocalReadCache().getMaxSize()) {
            cache.clear();
        }
        long expiresAt = System.currentTimeMillis() + properties.getLocalReadCache().getTtlMs();
        quotes.forEach(quote -> cache.put(quote.stockCode(), new Entry(quote, expiresAt)));
    }

    public void invalidate(String stockCode) {
        cache.remove(stockCode);
    }

    public void invalidateAll() {
        cache.clear();
    }

    public int size() {
        return cache.size();
    }

    private record Entry(QuoteResponse response, long expiresAt) {
    }
}
