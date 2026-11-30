package com.stocksim.stock.cache;

import com.stocksim.stock.event.QuoteChangedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** 事务提交后失效权威行情缓存；非事务调用（行情刷新/日切）用 fallbackExecution 同步生效。 */
@Component
public class QuoteCacheInvalidator {

    private final AuthoritativeQuoteCache cache;

    public QuoteCacheInvalidator(AuthoritativeQuoteCache cache) {
        this.cache = cache;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onQuoteChanged(QuoteChangedEvent event) {
        if (event.stockCode() == null) {
            cache.invalidateAll();
        } else {
            cache.invalidate(event.stockCode());
        }
    }
}
