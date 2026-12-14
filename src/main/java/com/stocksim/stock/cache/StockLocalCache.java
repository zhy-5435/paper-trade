package com.stocksim.stock.cache;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stocksim.common.properties.StockProperties;
import com.stocksim.stock.dto.StockResponse;
import com.stocksim.stock.entity.StockInfo;
import com.stocksim.stock.mapper.StockInfoMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 有界进程内股票元数据缓存（A4）：启动预加载、miss 回源 DB，创建/修改/停复牌由 AFTER_COMMIT 事件失效。
 * Redis/Bloom 仍保留给集群与兼容路径；本地缓存只服务单机下单热路径。
 */
@Component
public class StockLocalCache {

    private static final Logger log = LoggerFactory.getLogger(StockLocalCache.class);

    private final StockInfoMapper stockInfoMapper;
    private final StockProperties properties;
    private final ConcurrentHashMap<String, Entry> cache = new ConcurrentHashMap<>();

    public StockLocalCache(StockInfoMapper stockInfoMapper, StockProperties properties) {
        this.stockInfoMapper = stockInfoMapper;
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void preload() {
        if (!properties.getLocalCache().isEnabled()) {
            return;
        }
        try {
            List<StockInfo> all = stockInfoMapper.selectList(null);
            all.forEach(stock -> cache.put(stock.getStockCode(), new Entry(toResponse(stock), expiresAt())));
            log.info("股票元数据本地缓存预加载完成: size={}", cache.size());
        } catch (RuntimeException e) {
            log.warn("股票元数据本地缓存预加载失败，按 miss 回源 DB", e);
        }
    }

    public StockResponse get(String stockCode) {
        long now = System.currentTimeMillis();
        Entry cached = cache.get(stockCode);
        if (cached != null && cached.expiresAt > now) {
            return cached.response;
        }
        StockInfo stock = stockInfoMapper.selectOne(
                new LambdaQueryWrapper<StockInfo>().eq(StockInfo::getStockCode, stockCode));
        if (stock == null) {
            cache.remove(stockCode);
            return null;
        }
        StockResponse response = toResponse(stock);
        put(stockCode, response);
        return response;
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

    private void put(String stockCode, StockResponse response) {
        if (cache.size() >= properties.getLocalCache().getMaxSize()) {
            cache.clear();
        }
        cache.put(stockCode, new Entry(response, expiresAt()));
    }

    private long expiresAt() {
        return System.currentTimeMillis() + properties.getLocalCache().getTtlMs();
    }

    private static StockResponse toResponse(StockInfo stock) {
        return new StockResponse(stock.getStockCode(), stock.getStockName(), stock.getMarket(),
                stock.getBoardType(), stock.getIssuePrice(), stock.getPriceLimitRatio(),
                stock.getLotSize(), stock.getStatus(), stock.getListDate());
    }

    private record Entry(StockResponse response, long expiresAt) {
    }
}
