package com.stocksim.stock.cache;

import com.stocksim.common.cache.CacheKeys;
import com.stocksim.common.cache.RedisCacheClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 布隆自愈（CAC-01）：装入失败/Redis 丢失过滤器后处于降级态，定时全量重建；
 * 重建成功才恢复「判无即终审」。就绪时该任务为空转，开销为一次本地标志判断。
 */
@Component
public class StockBloomReseedTask {

    private static final Logger log = LoggerFactory.getLogger(StockBloomReseedTask.class);

    private final RedisCacheClient cacheClient;
    private final StockBloomSeeder seeder;

    public StockBloomReseedTask(RedisCacheClient cacheClient, StockBloomSeeder seeder) {
        this.cacheClient = cacheClient;
        this.seeder = seeder;
    }

    @Scheduled(fixedDelayString = "${stocksim.cache.bloom-reseed-interval-ms:60000}",
            initialDelayString = "${stocksim.cache.bloom-reseed-initial-delay-ms:60000}")
    public void reseedIfDegraded() {
        if (!cacheClient.isBloomDegraded(CacheKeys.BLOOM_STOCK)) {
            return;
        }
        try {
            if (seeder.seed()) {
                log.info("股票布隆过滤器自愈完成，恢复终审");
            }
        } catch (RuntimeException e) {
            log.warn("股票布隆过滤器自愈失败，等待下一轮", e);
        }
    }
}