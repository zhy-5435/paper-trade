package com.stocksim.common.config;

import org.redisson.config.SingleServerConfig;
import org.redisson.spring.starter.RedissonAutoConfigurationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 单机 Redisson 断连重试上限：默认重试会让账户锁 tryLock(3s) 在 Redis 不可达时
 * 长时间占住 HTTP 线程，违背受理 fail-fast 5001 约定。
 */
@Configuration
public class RedissonConfig {

    @Bean
    public RedissonAutoConfigurationCustomizer failFastCustomizer() {
        return config -> {
            if (!config.isSingleConfig()) {
                return;
            }
            SingleServerConfig single = config.useSingleServer();
            single.setConnectTimeout(1000);
            single.setTimeout(3000);
            single.setRetryAttempts(1);
            single.setRetryInterval(200);
        };
    }
}