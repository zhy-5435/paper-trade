package com.stocksim.stock.service;

import com.stocksim.stock.dto.QuoteResponse;

import java.math.BigDecimal;
import java.util.List;

public interface QuoteService {

    QuoteResponse getQuote(String stockCode);

    /**
     * 下单等强一致场景读取权威行情（CAC-03 修订）：进程内缓存命中直接返回，
     * miss 回源 DB；涨跌停/trade_date 由刷新、日切、管理端改价事件推送失效。
     */
    QuoteResponse getQuoteAuthoritative(String stockCode);

    /** N3 Q7：启动全量装载进程内权威行情缓存，返回装载只数 */
    int preloadAuthoritativeQuotes();

    List<QuoteResponse> batchQuotes(List<String> codes);

    int refreshAll(boolean ignoreSession);

    /** P4：成交回报同事务累加行情量额，CAS 冲突抛 SYSTEM_BUSY 由撮合引擎整笔重试 */
    void accumulateDeal(String stockCode, long qty, BigDecimal amount);
}