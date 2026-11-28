package com.stocksim.match.service;

import com.stocksim.common.Amounts;
import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.TradeCalendar;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.entity.DealRecord;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.stock.service.QuoteService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 成交事实落库（R2规划 Q4 的 T2'）：deal_record + 行情量额，幂等。
 * 不变量：deal_record 落库即成交事实，盘口扣减与 dealSeq 推进以本事务提交为准，不以消息发送结果为准。
 * 同步回报与 MQ BUY 本地执行器共用，落库口径只有一份；已存在则跳过插入与量额累加（防重复累加行情）。
 */
@Service
public class DealFactService {

    private final DealRecordMapper dealRecordMapper;
    private final QuoteService quoteService;
    private final DealBookingTaskService bookingTaskService;
    private final TradeOrderMapper tradeOrderMapper;

    public DealFactService(DealRecordMapper dealRecordMapper, QuoteService quoteService,
                           DealBookingTaskService bookingTaskService, TradeOrderMapper tradeOrderMapper) {
        this.dealRecordMapper = dealRecordMapper;
        this.quoteService = quoteService;
        this.bookingTaskService = bookingTaskService;
        this.tradeOrderMapper = tradeOrderMapper;
    }

    /** 幂等落成交事实：已存在返回 false（跳过），新落库返回 true。调用方事务内执行（同步 T2 / BUY 执行器 T2'）。 */
    @Transactional
    public boolean recordDealFact(DealContext ctx) {
        if (exists(ctx.dealNo())) {
            return false;
        }
        reserveOpenOrders(ctx.buyerOrderNo(), ctx.sellerOrderNo());
        long qty = ctx.dealQty();
        BigDecimal amount = Amounts.round2(ctx.dealPrice().multiply(BigDecimal.valueOf(qty)));
        DealRecord record = new DealRecord();
        record.setDealNo(ctx.dealNo());
        record.setStockCode(ctx.stockCode());
        record.setDealPrice(ctx.dealPrice());
        record.setDealQty(qty);
        record.setDealAmount(amount);
        record.setBuyerOrderNo(ctx.buyerOrderNo());
        record.setSellerOrderNo(ctx.sellerOrderNo());
        record.setBuyerUserId(ctx.buyerUserId());
        record.setSellerUserId(ctx.sellerUserId());
        record.setDealSeq(ctx.dealSeq());
        record.setDealTime(LocalDateTime.now(TradeCalendar.ZONE));
        dealRecordMapper.insert(record);
        // FUN-02：记账任务与成交事实同事务，记账状态不依赖消息可达性
        bookingTaskService.createTasks(ctx);
        // P4：行情量额由实际成交累加，与 deal_record 可勾稽
        quoteService.accumulateDeal(ctx.stockCode(), qty, amount);
        return true;
    }

    /** 回查/失败归类只查 DB 不查内存（Q4）：deal_record by deal_no 存在性 */
    public boolean exists(String dealNo) {
        return dealRecordMapper.countByDealNo(dealNo) > 0;
    }

    /**
     * 成交事实必须先锁定并确认双方订单仍开放，再插入 deal_record。
     * 撤单事务反向先锁同一订单行再复查成交事实，两者由 InnoDB 行锁串行化：
     * 撤单先提交则成交回滚；成交先提交则撤单看到事实并返回 4002。
     */
    private void reserveOpenOrders(String buyerOrderNo, String sellerOrderNo) {
        if (tradeOrderMapper.touchOpenOrder(buyerOrderNo) != 1
                || tradeOrderMapper.touchOpenOrder(sellerOrderNo) != 1) {
            throw new BizException(ErrorCode.MATCH_CONFLICT, "订单已终态，成交事实放弃落库");
        }
    }
}
