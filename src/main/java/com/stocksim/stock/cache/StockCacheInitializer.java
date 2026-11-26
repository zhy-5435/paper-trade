package com.stocksim.stock.cache;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动装入股票布隆过滤器（Q1：未初始化 contains 恒 false，必须先装入）。
 * Redis 不可用时保持降级，读路径按「不确定」回源 DB，不阻塞启动；由 StockBloomReseedTask 自愈。
 */
@Component
public class StockCacheInitializer implements ApplicationRunner {

    private final StockBloomSeeder seeder;

    public StockCacheInitializer(StockBloomSeeder seeder) {
        this.seeder = seeder;
    }

    @Override
    public void run(ApplicationArguments args) {
        seeder.seed();
    }
}