package com.stocksim.stock.event;

/**
 * 权威行情变更事件（N3 Q7）：事务提交后失效进程内行情缓存。
 * stockCode 为 null 表示全量失效（日切）。
 */
public record QuoteChangedEvent(String stockCode) {

    public static QuoteChangedEvent all() {
        return new QuoteChangedEvent(null);
    }
}
