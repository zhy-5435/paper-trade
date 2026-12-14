package com.stocksim.stock.cache;

import com.stocksim.stock.event.StockChangedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** 股票元数据提交后失效本地缓存；创建、修改、停复牌统一走该事件。 */
@Component
public class StockCacheInvalidator {

    private final StockLocalCache cache;

    public StockCacheInvalidator(StockLocalCache cache) {
        this.cache = cache;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onStockChanged(StockChangedEvent event) {
        if (event.stockCode() == null) {
            cache.invalidateAll();
        } else {
            cache.invalidate(event.stockCode());
        }
    }
}
