package com.stocksim.match.engine;

import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.BizException;
import com.stocksim.common.BookingInvariantException;
import com.stocksim.common.ErrorCode;
import com.stocksim.match.book.BookOrder;
import com.stocksim.match.notify.DealNotify;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;

final class DealExecutor {

    private static final Logger log = LoggerFactory.getLogger(DealExecutor.class);
    private static final int MAX_CAS_RETRY = 3;

    private DealExecutor() {
    }

    static boolean execute(DealNotify dealNotify, BizNoGenerator bizNoGenerator, DealSeq dealSeq,
                           String stockCode, BookOrder bid, BookOrder ask, BigDecimal price, long qty) {
        for (int attempt = 0; attempt < MAX_CAS_RETRY; attempt++) {
            String dealNo = bizNoGenerator.dealNo();
            long seq = dealSeq.next();
            DealContext ctx = new DealContext(dealNo, seq, stockCode, price, qty,
                    bid.getOrderNo(), ask.getOrderNo(), bid.getUserId(), ask.getUserId());
            try {
                dealNotify.onDeal(ctx);
                dealSeq.commit(seq);
                return true;
            } catch (BizException e) {
                if (e instanceof BookingInvariantException) {
                    log.error("成交记账不变量破坏(不可重试), dealNo={}", dealNo, e);
                    return false;
                }
                if (e.getErrorCode() == ErrorCode.SYSTEM_BUSY || e.getErrorCode() == ErrorCode.MATCH_CONFLICT) {
                    log.warn("成交记账CAS冲突重试, dealNo={}, attempt={}, code={}", dealNo, attempt, e.getErrorCode());
                    continue;
                }
                log.error("成交记账失败(不可重试), dealNo={}", dealNo, e);
                return false;
            } catch (Exception e) {
                log.error("成交记账异常, dealNo={}", dealNo, e);
                return false;
            }
        }
        log.error("成交CAS重试耗尽, stockCode={}, qty={}", stockCode, qty);
        return false;
    }
}
