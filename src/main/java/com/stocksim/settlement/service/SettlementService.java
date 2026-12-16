package com.stocksim.settlement.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.TradeCalendar;
import com.stocksim.common.cache.CacheKeys;
import com.stocksim.common.cache.RedisCacheClient;
import com.stocksim.common.lock.LockProvider;
import com.stocksim.match.engine.MatchDispatcher;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.service.impl.OrderCancelService;
import com.stocksim.order.util.OrderStateMachine;
import com.stocksim.position.entity.UserPosition;
import com.stocksim.position.mapper.UserPositionMapper;
import com.stocksim.settlement.dto.SettlementResult;
import com.stocksim.settlement.entity.SettlementBatch;
import com.stocksim.settlement.mapper.SettlementBatchMapper;
import com.stocksim.stock.entity.StockInfo;
import com.stocksim.stock.entity.StockQuote;
import com.stocksim.stock.mapper.StockInfoMapper;
import com.stocksim.stock.mapper.StockQuoteMapper;
import com.stocksim.stock.event.QuoteChangedEvent;
import com.stocksim.stock.util.PriceLimits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.stream.Collectors;

/**
 * 第一轮最小日切（R1规划§6.8），SET-01 起以 settlement_batch 驱动：
 * 同一 closeDate 只建一个批次（uk_trade_date），settle_step 记录进度，中断重跑从下一步续做；
 * 无参调用只续做未完成批次，开启新日切需显式指定 closeDate，重复触发幂等跳过。
 * 当前三步：过期撤单、行情日切、T+1 当日买入清零（SET-01 批次表驱动）。
 */
@Service
public class SettlementService {

    private static final Logger log = LoggerFactory.getLogger(SettlementService.class);
    private static final int MAX_CAS_RETRY = 3;
    private static final int REMARK_MAX_LEN = 200;

    private final TradeOrderMapper tradeOrderMapper;
    private final StockQuoteMapper stockQuoteMapper;
    private final StockInfoMapper stockInfoMapper;
    private final UserPositionMapper userPositionMapper;
    private final RedisCacheClient cacheClient;
    private final LockProvider lockProvider;
    private final OrderCancelService orderCancelService;
    private final SettlementBatchMapper batchMapper;
    private final MatchDispatcher dispatcher;
    private final ApplicationEventPublisher eventPublisher;

    public SettlementService(TradeOrderMapper tradeOrderMapper, StockQuoteMapper stockQuoteMapper,
                             StockInfoMapper stockInfoMapper, UserPositionMapper userPositionMapper,
                             RedisCacheClient cacheClient, LockProvider lockProvider,
                             OrderCancelService orderCancelService, SettlementBatchMapper batchMapper,
                             MatchDispatcher dispatcher, ApplicationEventPublisher eventPublisher) {
        this.tradeOrderMapper = tradeOrderMapper;
        this.stockQuoteMapper = stockQuoteMapper;
        this.stockInfoMapper = stockInfoMapper;
        this.userPositionMapper = userPositionMapper;
        this.cacheClient = cacheClient;
        this.lockProvider = lockProvider;
        this.orderCancelService = orderCancelService;
        this.batchMapper = batchMapper;
        this.dispatcher = dispatcher;
        this.eventPublisher = eventPublisher;
    }

    public SettlementResult run() {
        return run(null);
    }

    /**
     * @param requestedCloseDate 收盘交易日，null 表示只续做未完成批次；指定日期即开启该日清算（幂等）
     */
    public SettlementResult run(LocalDate requestedCloseDate) {
        Lock leader = lockProvider.settlementLeaderLock();
        boolean acquired;
        try {
            acquired = leader.tryLock(0, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(ErrorCode.SYSTEM_BUSY, "清算执行中");
        } catch (RuntimeException e) {
            throw new BizException(ErrorCode.SYSTEM_BUSY, "清算执行中");
        }
        if (!acquired) {
            throw new BizException(ErrorCode.SYSTEM_BUSY, "清算执行中");
        }
        try {
            return doRun(requestedCloseDate);
        } finally {
            leader.unlock();
        }
    }

    private SettlementResult doRun(LocalDate requestedCloseDate) {
        SettlementBatch open = batchMapper.selectOpenBatch();
        if (open != null) {
            if (requestedCloseDate != null && !requestedCloseDate.equals(open.getTradeDate())) {
                throw new BizException(ErrorCode.PARAM_ERROR,
                        "存在未完成清算批次 " + open.getTradeDate() + "（" + open.getBatchNo() + "），请先重跑完成");
            }
            log.info("续做未完成清算批次: batchNo={}, tradeDate={}, settleStep={}",
                    open.getBatchNo(), open.getTradeDate(), open.getSettleStep());
            return execute(open);
        }
        if (requestedCloseDate == null) {
            return SettlementResult.skipped("无未完成清算批次，跳过；开启新日切请指定 closeDate");
        }
        SettlementBatch existing = batchMapper.selectByTradeDate(requestedCloseDate);
        if (existing != null && existing.getStatus() != null
                && existing.getStatus() == SettlementBatch.STATUS_SUCCESS) {
            return new SettlementResult(0, 0, 0, requestedCloseDate,
                    TradeCalendar.nextTradingDay(requestedCloseDate), existing.getBatchNo(),
                    "交易日 " + requestedCloseDate + " 已日切完成，幂等跳过");
        }
        if (existing != null) {
            return execute(existing);
        }
        LocalDate minQuoteDate = stockQuoteMapper.selectMinTradeDate();
        if (minQuoteDate == null) {
            return SettlementResult.skipped("无行情数据，跳过日切");
        }
        if (!requestedCloseDate.equals(minQuoteDate)) {
            throw new BizException(ErrorCode.PARAM_ERROR,
                    "closeDate 应为当前最早未日切交易日 " + minQuoteDate);
        }
        return execute(openBatch(requestedCloseDate));
    }

    private SettlementBatch openBatch(LocalDate tradeDate) {
        long id = IdWorker.getId();
        SettlementBatch batch = new SettlementBatch();
        batch.setId(id);
        batch.setBatchNo("SB" + id);
        batch.setTradeDate(tradeDate);
        batch.setStatus(SettlementBatch.STATUS_RUNNING);
        batch.setSettleStep(SettlementBatch.STEP_NONE);
        batch.setTotalUserCount(0);
        batch.setDiffCount(0);
        batch.setStartTime(LocalDateTime.now(TradeCalendar.ZONE));
        try {
            batchMapper.insert(batch);
            return batch;
        } catch (DuplicateKeyException e) {
            SettlementBatch concurrent = batchMapper.selectByTradeDate(tradeDate);
            if (concurrent == null) {
                throw e;
            }
            return concurrent;
        }
    }

    private SettlementResult execute(SettlementBatch batch) {
        LocalDate closeDate = batch.getTradeDate();
        LocalDate nextDate = TradeCalendar.nextTradingDay(closeDate);
        int doneStep = batch.getSettleStep() == null ? SettlementBatch.STEP_NONE : batch.getSettleStep();
        int expired = 0;
        int cutQuotes = 0;
        int cleared = 0;
        boolean barrierHeld = false;
        try {
            dispatcher.drainAndHalt();
            barrierHeld = true;
            if (doneStep < SettlementBatch.STEP_ORDER_EXPIRED) {
                expired = expireOrders(closeDate);
                batchMapper.advanceStep(batch.getId(), SettlementBatch.STEP_ORDER_EXPIRED);
            }
            if (doneStep < SettlementBatch.STEP_QUOTE_CUT) {
                cutQuotes = cutQuotes(closeDate, nextDate);
                eventPublisher.publishEvent(QuoteChangedEvent.all());
                batchMapper.advanceStep(batch.getId(), SettlementBatch.STEP_QUOTE_CUT);
            }
            if (doneStep < SettlementBatch.STEP_TODAY_BUY_CLEARED) {
                cleared = clearTodayBuy(closeDate);
                batchMapper.advanceStep(batch.getId(), SettlementBatch.STEP_TODAY_BUY_CLEARED);
            }
            cacheClient.deleteByPattern(CacheKeys.QUOTE_PATTERN);
            batchMapper.finish(batch.getId(), SettlementBatch.STEP_TODAY_BUY_CLEARED, "最小日切三步完成");
        } catch (RuntimeException e) {
            try {
                batchMapper.markInterrupted(batch.getId(), truncate(e.getMessage()));
            } catch (RuntimeException remarkError) {
                log.warn("记录清算中断备注失败: batchNo={}", batch.getBatchNo(), remarkError);
            }
            throw e;
        } finally {
            if (barrierHeld) {
                dispatcher.resume();
            }
        }
        log.info("最小日切完成: batchNo={}, closeDate={}, nextDate={}, 过期撤单={}, 行情日切={}, T+1清零={}, 起始步骤={}",
                batch.getBatchNo(), closeDate, nextDate, expired, cutQuotes, cleared, doneStep);
        return new SettlementResult(expired, cutQuotes, cleared, closeDate, nextDate, batch.getBatchNo(),
                doneStep == SettlementBatch.STEP_NONE ? "日切完成" : "续做完成（自步骤 " + doneStep + "）");
    }

    private static String truncate(String message) {
        if (message == null) {
            return "未知异常";
        }
        return message.length() <= REMARK_MAX_LEN ? message : message.substring(0, REMARK_MAX_LEN);
    }

    /** 步骤1：扫 trade_date<=收盘日 的未成交完订单（Q12 防日切后缓存旧日期下单永不过期），逐单走撤单核心。 */
    private int expireOrders(LocalDate closeDate) {
        List<TradeOrder> openOrders = tradeOrderMapper.selectList(
                new LambdaQueryWrapper<TradeOrder>()
                        .le(TradeOrder::getTradeDate, closeDate)
                        .in(TradeOrder::getStatus, OrderStateMachine.PENDING, OrderStateMachine.PARTIAL_FILLED)
                        .orderByAsc(TradeOrder::getStockCode, TradeOrder::getId));
        int expired = 0;
        for (TradeOrder order : openOrders) {
            if (orderCancelService.expireOne(order.getOrderNo(), order.getStockCode())) {
                expired++;
            }
        }
        return expired;
    }

    /** 步骤2：逐股 WHERE trade_date=收盘日 日切，version CAS，已日切不再命中（幂等） */
    private int cutQuotes(LocalDate closeDate, LocalDate nextDate) {
        Map<String, BigDecimal> ratios = stockInfoMapper.selectList(null).stream()
                .collect(Collectors.toMap(StockInfo::getStockCode, StockInfo::getPriceLimitRatio));
        List<StockQuote> quotes = stockQuoteMapper.selectList(
                new LambdaQueryWrapper<StockQuote>().eq(StockQuote::getTradeDate, closeDate));
        int cut = 0;
        for (StockQuote quote : quotes) {
            BigDecimal ratio = ratios.get(quote.getStockCode());
            if (ratio == null) {
                log.warn("行情缺少涨跌停比例，跳过日切: stockCode={}", quote.getStockCode());
                continue;
            }
            if (cutOneQuote(quote.getStockCode(), closeDate, nextDate, ratio)) {
                cut++;
            }
        }
        return cut;
    }

    private boolean cutOneQuote(String stockCode, LocalDate closeDate, LocalDate nextDate, BigDecimal ratio) {
        for (int attempt = 0; attempt < MAX_CAS_RETRY; attempt++) {
            StockQuote current = stockQuoteMapper.selectOne(
                    new LambdaQueryWrapper<StockQuote>().eq(StockQuote::getStockCode, stockCode));
            if (current == null || !closeDate.equals(current.getTradeDate())) {
                return false;
            }
            BigDecimal newPreClose = current.getLatestPrice();
            int rows = stockQuoteMapper.update(null, new LambdaUpdateWrapper<StockQuote>()
                    .eq(StockQuote::getId, current.getId())
                    .eq(StockQuote::getTradeDate, closeDate)
                    .eq(StockQuote::getVersion, current.getVersion())
                    .set(StockQuote::getPreClosePrice, newPreClose)
                    .set(StockQuote::getLimitUpPrice, PriceLimits.up(newPreClose, ratio))
                    .set(StockQuote::getLimitDownPrice, PriceLimits.down(newPreClose, ratio))
                    .set(StockQuote::getOpenPrice, null)
                    .set(StockQuote::getHighPrice, null)
                    .set(StockQuote::getLowPrice, null)
                    .set(StockQuote::getTotalVolume, 0L)
                    .set(StockQuote::getTotalAmount, BigDecimal.ZERO)
                    .set(StockQuote::getChangeRatio, BigDecimal.ZERO)
                    .set(StockQuote::getTradeDate, nextDate)
                    .set(StockQuote::getVersion, current.getVersion() + 1)
                    .set(StockQuote::getQuoteTime, LocalDateTime.now(TradeCalendar.ZONE)));
            if (rows > 0) {
                return true;
            }
        }
        throw new BizException(ErrorCode.SYSTEM_BUSY, "行情日切并发冲突: " + stockCode);
    }

    /**
     * 步骤3：T+1 当日买入清零（不落流水，03§四.7 口径），幂等。
     * SET-02：只清归属日 <= 收盘日的 today_buy；次日成交即使并发落库也不受影响，
     * 旧交易日迟到的记账记录带旧日期，不会重新冻结到次日（可卖判断按 today_buy_date 与行情日比较）。
     */
    private int clearTodayBuy(LocalDate closeDate) {
        return userPositionMapper.update(null, new LambdaUpdateWrapper<UserPosition>()
                .gt(UserPosition::getTodayBuyQty, 0)
                .and(w -> w.isNull(UserPosition::getTodayBuyDate)
                        .or().le(UserPosition::getTodayBuyDate, closeDate))
                .set(UserPosition::getTodayBuyQty, 0L)
                .set(UserPosition::getTodayBuyDate, null));
    }
}