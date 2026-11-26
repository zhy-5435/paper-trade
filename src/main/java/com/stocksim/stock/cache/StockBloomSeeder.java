package com.stocksim.stock.cache;

import com.stocksim.common.cache.CacheKeys;
import com.stocksim.common.cache.RedisCacheClient;
import com.stocksim.common.properties.CacheProperties;
import com.stocksim.stock.entity.StockInfo;
import com.stocksim.stock.mapper.StockInfoMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 股票布隆过滤器全量装入（CAC-01）：启动初始化与降级后的定时重建共用。
 * 只有初始化 + 全部代码装入都成功才 markBloomHealthy（恢复「判无即终审」）；
 * 任一环节失败即保持降级，读路径回源 DB，等下一轮重建自愈。
 */
@Component
public class StockBloomSeeder {

    private static final Logger log = LoggerFactory.getLogger(StockBloomSeeder.class);

    private final RedisCacheClient cacheClient;
    private final CacheProperties cacheProperties;
    private final StockInfoMapper stockInfoMapper;

    public StockBloomSeeder(RedisCacheClient cacheClient, CacheProperties cacheProperties,
                            StockInfoMapper stockInfoMapper) {
        this.cacheClient = cacheClient;
        this.cacheProperties = cacheProperties;
        this.stockInfoMapper = stockInfoMapper;
    }

    /** @return true 表示布隆已就绪并恢复终审 */
    public boolean seed() {
        long failureVersion = cacheClient.bloomFailureVersion();
        if (!cacheClient.initBloom(CacheKeys.BLOOM_STOCK,
                cacheProperties.getBloomExpectedInsertions(), cacheProperties.getBloomFalseProbability())) {
            log.warn("股票布隆初始化失败，读路径降级回源 DB，等待重建");
            return false;
        }
        List<StockInfo> stocks = stockInfoMapper.selectList(null);
        if (!cacheClient.bloomAdd(CacheKeys.BLOOM_STOCK, RedisCacheClient.BLOOM_PROBE)) {
            log.warn("股票布隆哨兵装入失败，读路径降级回源 DB，等待重建");
            return false;
        }
        for (int i = 0; i < stocks.size(); i++) {
            if (!cacheClient.bloomAdd(CacheKeys.BLOOM_STOCK, stocks.get(i).getStockCode())) {
                log.warn("股票布隆装入不完整，读路径降级回源 DB，等待重建, 已装入={}/{}", i, stocks.size());
                return false;
            }
        }
        if (!cacheClient.markBloomHealthyIfUnchanged(CacheKeys.BLOOM_STOCK, failureVersion)) {
            log.warn("股票布隆重建期间发生新的装入失败，保持降级，等待下一轮");
            return false;
        }
        log.info("股票布隆过滤器就绪, 装入代码数={}", stocks.size());
        return true;
    }
}