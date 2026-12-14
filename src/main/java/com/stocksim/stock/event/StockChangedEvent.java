package com.stocksim.stock.event;

/** 股票元数据创建/修改后发布；AFTER_COMMIT 失效本地元数据缓存。 */
public record StockChangedEvent(String stockCode) {
}
