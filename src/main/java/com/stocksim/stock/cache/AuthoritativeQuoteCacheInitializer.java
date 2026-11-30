package com.stocksim.stock.cache;

import com.stocksim.stock.service.QuoteService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** 启动全量装载权威行情缓存（N3 Q7），miss 时仍按单只回源 DB。 */
@Component
public class AuthoritativeQuoteCacheInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AuthoritativeQuoteCacheInitializer.class);

    private final QuoteService quoteService;

    public AuthoritativeQuoteCacheInitializer(QuoteService quoteService) {
        this.quoteService = quoteService;
    }

    @Override
    public void run(ApplicationArguments args) {
        int loaded = quoteService.preloadAuthoritativeQuotes();
        log.info("权威行情缓存装载完成, stocks={}", loaded);
    }
}
