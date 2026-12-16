package com.stocksim.settlement.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.TradeCalendar;
import com.stocksim.common.cache.CacheKeys;
import com.stocksim.common.cache.RedisCacheClient;
import com.stocksim.common.lock.LocalLockProvider;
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
import com.stocksim.stock.event.QuoteChangedEvent;
import com.stocksim.stock.mapper.StockInfoMapper;
import com.stocksim.stock.mapper.StockQuoteMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SettlementServiceTest {

    private static final String STOCK = "600000";
    private static final LocalDate D = LocalDate.of(2026, 11, 13);
    private static final LocalDate NEXT_D = TradeCalendar.nextTradingDay(D);
    private static final long BATCH_ID = 9L;

    @Mock
    private TradeOrderMapper tradeOrderMapper;
    @Mock
    private StockQuoteMapper stockQuoteMapper;
    @Mock
    private StockInfoMapper stockInfoMapper;
    @Mock
    private UserPositionMapper userPositionMapper;
    @Mock
    private OrderCancelService orderCancelService;
    @Mock
    private MatchDispatcher dispatcher;
    @Mock
    private RedisCacheClient cacheClient;
    @Mock
    private SettlementBatchMapper batchMapper;
    @Mock
    private ApplicationEventPublisher eventPublisher;

    private SettlementService service;

    @BeforeAll
    static void initMybatisPlusCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, StockQuote.class);
        TableInfoHelper.initTableInfo(assistant, UserPosition.class);
    }

    @BeforeEach
    void setUp() {
        service = new SettlementService(tradeOrderMapper, stockQuoteMapper, stockInfoMapper,
                userPositionMapper, cacheClient, new LocalLockProvider(), orderCancelService, batchMapper, dispatcher,
                eventPublisher);
        lenient().when(orderCancelService.expireOne(any(), any())).thenReturn(true);
        lenient().when(batchMapper.selectOpenBatch()).thenReturn(null);
        lenient().when(batchMapper.selectByTradeDate(any())).thenReturn(null);
        lenient().when(batchMapper.insert(any(SettlementBatch.class))).thenReturn(1);
        lenient().when(stockQuoteMapper.selectMinTradeDate()).thenReturn(D);
    }

    private SettlementBatch batch(int step, int status) {
        SettlementBatch b = new SettlementBatch();
        b.setId(BATCH_ID);
        b.setBatchNo("SB" + BATCH_ID);
        b.setTradeDate(D);
        b.setStatus(status);
        b.setSettleStep(step);
        return b;
    }

    private StockQuote quote(LocalDate tradeDate) {
        StockQuote q = new StockQuote();
        q.setId(1L);
        q.setStockCode(STOCK);
        q.setTradeDate(tradeDate);
        q.setPreClosePrice(new BigDecimal("10.00"));
        q.setLatestPrice(new BigDecimal("10.00"));
        q.setOpenPrice(new BigDecimal("10.00"));
        q.setHighPrice(new BigDecimal("10.50"));
        q.setLowPrice(new BigDecimal("9.50"));
        q.setLimitUpPrice(new BigDecimal("11.00"));
        q.setLimitDownPrice(new BigDecimal("9.00"));
        q.setTotalVolume(100L);
        q.setTotalAmount(new BigDecimal("1000.00"));
        q.setChangeRatio(BigDecimal.ZERO);
        q.setVersion(0);
        return q;
    }

    private TradeOrder order(long id, String orderNo, String stockCode, int status) {
        TradeOrder o = new TradeOrder();
        o.setId(id);
        o.setOrderNo(orderNo);
        o.setStockCode(stockCode);
        o.setStatus(status);
        o.setTradeDate(D);
        return o;
    }

    private StockInfo stockInfo() {
        StockInfo s = new StockInfo();
        s.setStockCode(STOCK);
        s.setPriceLimitRatio(new BigDecimal("0.10"));
        return s;
    }

    private void stubQuoteCut() {
        when(stockInfoMapper.selectList(null)).thenReturn(List.of(stockInfo()));
        when(stockQuoteMapper.selectList(any())).thenReturn(List.of(quote(D)));
        when(stockQuoteMapper.selectOne(any())).thenReturn(quote(D));
        when(stockQuoteMapper.update(any(), any())).thenReturn(1);
    }

    @Test
    void fullRunExpiresBuyCutQuoteClearsTodayBuy() {
        TradeOrder order = order(1L, "B1", STOCK, OrderStateMachine.PENDING);
        stubQuoteCut();
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(userPositionMapper.update(any(), any())).thenReturn(2);

        SettlementResult result = service.run(D);

        assertThat(result.expiredOrders()).isEqualTo(1);
        assertThat(result.cutQuotes()).isEqualTo(1);
        assertThat(result.clearedPositions()).isEqualTo(2);
        assertThat(result.closeDate()).isEqualTo(D);
        assertThat(result.nextDate()).isEqualTo(NEXT_D);
        assertThat(NEXT_D).isEqualTo(LocalDate.of(2026, 11, 16));
        assertThat(result.message()).isEqualTo("日切完成");

        ArgumentCaptor<SettlementBatch> created = ArgumentCaptor.forClass(SettlementBatch.class);
        verify(batchMapper).insert(created.capture());
        assertThat(created.getValue().getTradeDate()).isEqualTo(D);
        assertThat(created.getValue().getStatus()).isEqualTo(SettlementBatch.STATUS_RUNNING);
        assertThat(created.getValue().getSettleStep()).isZero();
        assertThat(result.batchNo()).isEqualTo(created.getValue().getBatchNo());
        verify(batchMapper).advanceStep(created.getValue().getId(), SettlementBatch.STEP_ORDER_EXPIRED);
        verify(batchMapper).advanceStep(created.getValue().getId(), SettlementBatch.STEP_QUOTE_CUT);
        verify(batchMapper).advanceStep(created.getValue().getId(), SettlementBatch.STEP_TODAY_BUY_CLEARED);
        verify(batchMapper).finish(created.getValue().getId(), SettlementBatch.STEP_TODAY_BUY_CLEARED, "最小日切三步完成");
        verify(batchMapper, never()).markInterrupted(anyLong(), any());
        InOrder barrierOrder = inOrder(dispatcher, batchMapper);
        barrierOrder.verify(dispatcher).drainAndHalt();
        barrierOrder.verify(batchMapper).finish(created.getValue().getId(), SettlementBatch.STEP_TODAY_BUY_CLEARED, "最小日切三步完成");
        barrierOrder.verify(dispatcher).resume();

        verify(orderCancelService).expireOne("B1", STOCK);

        ArgumentCaptor<LambdaUpdateWrapper<StockQuote>> quoteUpdate =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(stockQuoteMapper).update(any(), quoteUpdate.capture());
        Map<String, Object> params = quoteUpdate.getValue().getParamNameValuePairs();
        assertThat(params.values()).contains(NEXT_D, new BigDecimal("11.00"),
                new BigDecimal("9.00"), new BigDecimal("10.00"), 0L);
    }

    @Test
    void dayCutEvictsAllQuoteCache() {
        stubQuoteCut();
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of());
        when(userPositionMapper.update(any(), any())).thenReturn(0);

        SettlementResult result = service.run(D);

        assertThat(result.closeDate()).isEqualTo(D);
        verify(cacheClient).deleteByPattern(CacheKeys.QUOTE_PATTERN);
        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(event.capture());
        assertThat(event.getValue()).isEqualTo(QuoteChangedEvent.all());
    }

    @Test
    void runWithoutCloseDateSkipsWhenNoOpenBatch() {
        SettlementResult result = service.run();

        assertThat(result.batchNo()).isNull();
        assertThat(result.message()).contains("无未完成清算批次");
        verify(batchMapper, never()).insert(any(SettlementBatch.class));
        verifyNoInteractions(tradeOrderMapper, stockInfoMapper, userPositionMapper, cacheClient);
    }

    @Test
    void completedBatchForSameDateSkipsIdempotently() {
        SettlementBatch done = batch(SettlementBatch.STEP_TODAY_BUY_CLEARED, SettlementBatch.STATUS_SUCCESS);
        when(batchMapper.selectByTradeDate(D)).thenReturn(done);

        SettlementResult result = service.run(D);

        assertThat(result.expiredOrders()).isZero();
        assertThat(result.cutQuotes()).isZero();
        assertThat(result.clearedPositions()).isZero();
        assertThat(result.closeDate()).isEqualTo(D);
        assertThat(result.nextDate()).isEqualTo(NEXT_D);
        assertThat(result.batchNo()).isEqualTo("SB9");
        assertThat(result.message()).contains("已日切完成");
        verify(batchMapper, never()).insert(any(SettlementBatch.class));
        verify(batchMapper, never()).advanceStep(anyLong(), anyInt());
        verify(batchMapper, never()).finish(anyLong(), anyInt(), any());
        verifyNoInteractions(tradeOrderMapper, stockInfoMapper, userPositionMapper, cacheClient);
        verify(stockQuoteMapper, never()).selectMinTradeDate();
    }

    @Test
    void rejectsNewBatchWhileOpenBatchOfOtherDateExists() {
        when(batchMapper.selectOpenBatch())
                .thenReturn(batch(SettlementBatch.STEP_ORDER_EXPIRED, SettlementBatch.STATUS_RUNNING));

        Throwable thrown = catchThrowable(() -> service.run(NEXT_D));

        assertThat(thrown).isInstanceOf(BizException.class);
        assertThat(((BizException) thrown).getErrorCode()).isEqualTo(ErrorCode.PARAM_ERROR);
        verify(batchMapper, never()).insert(any(SettlementBatch.class));
        verifyNoInteractions(tradeOrderMapper, stockQuoteMapper, userPositionMapper);
    }

    @Test
    void closeDateMustEqualEarliestUnsettledQuoteDate() {
        Throwable thrown = catchThrowable(() -> service.run(NEXT_D));

        assertThat(thrown).isInstanceOf(BizException.class);
        assertThat(((BizException) thrown).getErrorCode()).isEqualTo(ErrorCode.PARAM_ERROR);
        assertThat(thrown.getMessage()).contains(D.toString());
        verify(batchMapper, never()).insert(any(SettlementBatch.class));
        verifyNoInteractions(tradeOrderMapper, userPositionMapper, cacheClient);
    }

    @Test
    void resumeOpenBatchSkipsCompletedSteps() {
        when(batchMapper.selectOpenBatch())
                .thenReturn(batch(SettlementBatch.STEP_ORDER_EXPIRED, SettlementBatch.STATUS_RUNNING));
        stubQuoteCut();
        when(userPositionMapper.update(any(), any())).thenReturn(1);

        SettlementResult result = service.run();

        assertThat(result.expiredOrders()).isZero();
        assertThat(result.cutQuotes()).isEqualTo(1);
        assertThat(result.clearedPositions()).isEqualTo(1);
        assertThat(result.batchNo()).isEqualTo("SB9");
        assertThat(result.message()).contains("续做完成");
        verify(batchMapper, never()).insert(any(SettlementBatch.class));
        verifyNoInteractions(tradeOrderMapper);
        verify(batchMapper).advanceStep(BATCH_ID, SettlementBatch.STEP_QUOTE_CUT);
        verify(batchMapper).advanceStep(BATCH_ID, SettlementBatch.STEP_TODAY_BUY_CLEARED);
        verify(batchMapper).finish(BATCH_ID, SettlementBatch.STEP_TODAY_BUY_CLEARED, "最小日切三步完成");
        verify(cacheClient).deleteByPattern(CacheKeys.QUOTE_PATTERN);
    }

    @Test
    void resumeAllowedWithMatchingCloseDate() {
        SettlementBatch open = batch(SettlementBatch.STEP_TODAY_BUY_CLEARED, SettlementBatch.STATUS_RUNNING);
        when(batchMapper.selectOpenBatch()).thenReturn(open);

        SettlementResult result = service.run(D);

        assertThat(result.closeDate()).isEqualTo(D);
        assertThat(result.batchNo()).isEqualTo("SB9");
        verify(batchMapper).finish(BATCH_ID, SettlementBatch.STEP_TODAY_BUY_CLEARED, "最小日切三步完成");
        verifyNoInteractions(tradeOrderMapper, stockInfoMapper, stockQuoteMapper);
    }

    @Test
    void interruptedBatchKeepsRunningAndRecordsRemark() {
        when(batchMapper.selectOpenBatch())
                .thenReturn(batch(SettlementBatch.STEP_ORDER_EXPIRED, SettlementBatch.STATUS_RUNNING));
        when(stockInfoMapper.selectList(null)).thenReturn(List.of(stockInfo()));
        when(stockQuoteMapper.selectList(any())).thenReturn(List.of(quote(D)));
        when(stockQuoteMapper.selectOne(any())).thenReturn(quote(D));
        when(stockQuoteMapper.update(any(), any())).thenReturn(0);

        Throwable thrown = catchThrowable(() -> service.run());

        assertThat(thrown).isInstanceOf(BizException.class);
        assertThat(((BizException) thrown).getErrorCode()).isEqualTo(ErrorCode.SYSTEM_BUSY);
        verify(batchMapper, never()).advanceStep(anyLong(), eq(SettlementBatch.STEP_QUOTE_CUT));
        verify(batchMapper, never()).finish(anyLong(), anyInt(), any());
        verify(batchMapper).markInterrupted(eq(BATCH_ID), contains("并发冲突"));
        verify(cacheClient, never()).deleteByPattern(any());
        verify(dispatcher).resume();
    }

    @Test
    void noQuotesEarlyReturn() {
        when(stockQuoteMapper.selectMinTradeDate()).thenReturn(null);

        SettlementResult result = service.run(D);

        assertThat(result.expiredOrders()).isZero();
        assertThat(result.cutQuotes()).isZero();
        assertThat(result.clearedPositions()).isZero();
        assertThat(result.closeDate()).isNull();
        assertThat(result.nextDate()).isNull();
        assertThat(result.message()).contains("无行情数据");
        verifyNoInteractions(tradeOrderMapper, stockInfoMapper, userPositionMapper, cacheClient);
        verify(batchMapper, never()).insert(any(SettlementBatch.class));
        verify(stockQuoteMapper, never()).selectList(any());
        verify(stockQuoteMapper, never()).update(any(), any());
    }

    @Test
    void expireDelegatesEveryOpenOrderAndCountsSuccess() {
        TradeOrder buy = order(1L, "B1", STOCK, OrderStateMachine.PENDING);
        TradeOrder sell = order(2L, "S1", STOCK, OrderStateMachine.PARTIAL_FILLED);
        stubQuoteCut();
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(buy, sell));
        when(orderCancelService.expireOne("B1", STOCK)).thenReturn(true);
        when(orderCancelService.expireOne("S1", STOCK)).thenReturn(false);

        SettlementResult result = service.run(D);

        assertThat(result.expiredOrders()).isEqualTo(1);
        verify(orderCancelService).expireOne("B1", STOCK);
        verify(orderCancelService).expireOne("S1", STOCK);
    }

    @Test
    void expireContinuesAfterOneOrderFails() {
        TradeOrder first = order(1L, "B1", STOCK, OrderStateMachine.PENDING);
        TradeOrder second = order(2L, "B2", STOCK, OrderStateMachine.PENDING);
        stubQuoteCut();
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(first, second));
        when(orderCancelService.expireOne("B1", STOCK)).thenReturn(false);
        when(orderCancelService.expireOne("B2", STOCK)).thenReturn(true);

        SettlementResult result = service.run(D);

        assertThat(result.expiredOrders()).isEqualTo(1);
        verify(orderCancelService, times(2)).expireOne(any(), eq(STOCK));
    }

    @Test
    void quoteIdempotentWhenAlreadyCut() {
        when(stockInfoMapper.selectList(null)).thenReturn(List.of(stockInfo()));
        when(stockQuoteMapper.selectList(any())).thenReturn(List.of(quote(D)));
        when(stockQuoteMapper.selectOne(any())).thenReturn(quote(NEXT_D));

        SettlementResult result = service.run(D);

        assertThat(result.cutQuotes()).isZero();
        verify(stockQuoteMapper, never()).update(any(), any());
    }

    @Test
    void quoteVersionConflictRetries() {
        StockQuote q = quote(D);
        when(stockInfoMapper.selectList(null)).thenReturn(List.of(stockInfo()));
        when(stockQuoteMapper.selectList(any())).thenReturn(List.of(q));
        when(stockQuoteMapper.selectOne(any())).thenReturn(q);
        when(stockQuoteMapper.update(any(), any())).thenReturn(0, 1);

        SettlementResult result = service.run(D);

        assertThat(result.cutQuotes()).isEqualTo(1);
        verify(stockQuoteMapper, times(2)).update(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void clearTodayBuyReturnsAffectedRows() {
        when(userPositionMapper.update(any(), any())).thenReturn(3);

        SettlementResult result = service.run(D);

        assertThat(result.clearedPositions()).isEqualTo(3);
        assertThat(result.expiredOrders()).isZero();
        assertThat(result.cutQuotes()).isZero();

        ArgumentCaptor<LambdaUpdateWrapper<UserPosition>> clear =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(userPositionMapper).update(any(), clear.capture());
        assertThat(clear.getValue().getSqlSegment()).contains("today_buy_date");
        assertThat(clear.getValue().getParamNameValuePairs().values()).contains(D);
    }
}
