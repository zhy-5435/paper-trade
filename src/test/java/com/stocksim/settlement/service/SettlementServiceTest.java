package com.stocksim.settlement.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.stocksim.account.service.AccountService;
import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.TradeCalendar;
import com.stocksim.common.cache.CacheKeys;
import com.stocksim.common.cache.RedisCacheClient;
import com.stocksim.common.lock.LocalLockProvider;
import com.stocksim.match.book.BookOrder;
import com.stocksim.match.book.InMemoryOrderBook;
import com.stocksim.match.engine.MatchDispatcher;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.service.OrderCancelCore;
import com.stocksim.order.service.OrderService;
import com.stocksim.order.service.impl.OrderCancelService;
import com.stocksim.order.util.OrderStateMachine;
import com.stocksim.position.entity.UserPosition;
import com.stocksim.position.mapper.UserPositionMapper;
import com.stocksim.position.service.PositionService;
import com.stocksim.settlement.dto.SettlementResult;
import com.stocksim.settlement.entity.SettlementBatch;
import com.stocksim.settlement.mapper.SettlementBatchMapper;
import com.stocksim.stock.entity.StockInfo;
import com.stocksim.stock.entity.StockQuote;
import com.stocksim.stock.mapper.StockInfoMapper;
import com.stocksim.stock.mapper.StockQuoteMapper;
import com.stocksim.stock.event.QuoteChangedEvent;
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
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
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
    private AccountService accountService;
    @Mock
    private PositionService positionService;
    @Mock
    private OrderService orderService;
    @Mock
    private MatchDispatcher dispatcher;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Mock
    private RedisCacheClient cacheClient;
    @Mock
    private DealRecordMapper dealRecordMapper;
    @Mock
    private SettlementBatchMapper batchMapper;
    @Mock
    private ApplicationEventPublisher eventPublisher;

    private InMemoryOrderBook book;
    private SettlementService service;

    @BeforeAll
    static void initMybatisPlusCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, StockQuote.class);
        TableInfoHelper.initTableInfo(assistant, UserPosition.class);
    }

    @BeforeEach
    void setUp() {
        book = new InMemoryOrderBook();
        OrderCancelCore core = new OrderCancelCore(tradeOrderMapper, dealRecordMapper,
                accountService, positionService, orderService, transactionTemplate);
        OrderCancelService cancelService = new OrderCancelService(tradeOrderMapper, core,
                dispatcher, new LocalLockProvider());
        service = new SettlementService(tradeOrderMapper, stockQuoteMapper, stockInfoMapper,
                userPositionMapper, cacheClient, new LocalLockProvider(), cancelService, batchMapper, dispatcher,
                eventPublisher);
        lenient().when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(new SimpleTransactionStatus());
        });
        lenient().doAnswer(inv -> {
            book.remove(inv.getArgument(1));
            return null;
        }).when(dispatcher).removeFromBook(any(), any());
        lenient().when(orderService.casTransit(any(TradeOrder.class), anyInt(), any(TradeOrder.class), anyInt(), any()))
                .thenReturn(true);
        lenient().when(dealRecordMapper.sumDealQtyByOrderNo(any())).thenReturn(0L);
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

    private TradeOrder buyOrder(int status, String frozenAmount) {
        TradeOrder o = new TradeOrder();
        o.setId(1L);
        o.setOrderNo("B1");
        o.setUserId(2L);
        o.setStockCode(STOCK);
        o.setDirection(1);
        o.setEntrustPrice(new BigDecimal("10.00"));
        o.setEntrustQty(100L);
        o.setMatchedQty(0L);
        o.setFrozenAmount(new BigDecimal(frozenAmount));
        o.setFrozenQty(0L);
        o.setStatus(status);
        o.setTradeDate(D);
        o.setVersion(0);
        return o;
    }

    private TradeOrder sellOrder(int status, long frozenQty) {
        TradeOrder o = new TradeOrder();
        o.setId(2L);
        o.setOrderNo("S1");
        o.setUserId(3L);
        o.setStockCode(STOCK);
        o.setDirection(2);
        o.setEntrustPrice(new BigDecimal("10.00"));
        o.setEntrustQty(100L);
        o.setMatchedQty(0L);
        o.setFrozenAmount(BigDecimal.ZERO);
        o.setFrozenQty(frozenQty);
        o.setStatus(status);
        o.setTradeDate(D);
        o.setVersion(0);
        return o;
    }

    private StockInfo stockInfo() {
        StockInfo s = new StockInfo();
        s.setStockCode(STOCK);
        s.setPriceLimitRatio(new BigDecimal("0.10"));
        return s;
    }

    private void addBuyToBook() {
        book.add(new BookOrder(1L, "B1", 2L, STOCK, 1, new BigDecimal("10.00"), 100L, LocalDateTime.now()));
    }

    private void stubQuoteCut() {
        when(stockInfoMapper.selectList(null)).thenReturn(List.of(stockInfo()));
        when(stockQuoteMapper.selectList(any())).thenReturn(List.of(quote(D)));
        when(stockQuoteMapper.selectOne(any())).thenReturn(quote(D));
        when(stockQuoteMapper.update(any(), any())).thenReturn(1);
    }

    @Test
    void fullRunExpiresBuyCutQuoteClearsTodayBuy() {
        TradeOrder order = buyOrder(OrderStateMachine.PENDING, "1000.00");
        addBuyToBook();
        stubQuoteCut();
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(tradeOrderMapper.selectByOrderNoForUpdate(any())).thenReturn(order);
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

        verify(accountService).unfreeze(2L, new BigDecimal("1000.00"), "B1C4", "B1");
        verifyNoInteractions(positionService);
        assertThat(book.contains("B1")).isFalse();

        ArgumentCaptor<TradeOrder> update = ArgumentCaptor.forClass(TradeOrder.class);
        verify(orderService).casTransit(any(TradeOrder.class), eq(OrderStateMachine.EXPIRED), update.capture(), eq(3), isNull());
        assertThat(update.getValue().getRejectReason()).isEqualTo("日切过期撤单");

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
        verifyNoInteractions(tradeOrderMapper, accountService, positionService, stockInfoMapper,
                userPositionMapper, cacheClient);
        verify(batchMapper, never()).insert(any(SettlementBatch.class));
        verify(stockQuoteMapper, never()).selectList(any());
        verify(stockQuoteMapper, never()).update(any(), any());
    }

    @Test
    void expireSellUnfreezesPosition() {
        TradeOrder order = sellOrder(OrderStateMachine.PENDING, 100L);
        book.add(new BookOrder(2L, "S1", 3L, STOCK, 2, new BigDecimal("10.00"), 100L, LocalDateTime.now()));
        stubQuoteCut();
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(tradeOrderMapper.selectByOrderNoForUpdate(any())).thenReturn(order);

        SettlementResult result = service.run(D);

        assertThat(result.expiredOrders()).isEqualTo(1);
        verify(positionService).unfreeze(3L, STOCK, 100L, "S1C5", "S1");
        verifyNoInteractions(accountService);
        assertThat(book.contains("S1")).isFalse();
    }

    @Test
    void expirePartialBuyUnfreezesExactRemainder() {
        TradeOrder order = buyOrder(OrderStateMachine.PARTIAL_FILLED, "1002.50");
        stubQuoteCut();
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(tradeOrderMapper.selectByOrderNoForUpdate(any())).thenReturn(order);

        SettlementResult result = service.run(D);

        assertThat(result.expiredOrders()).isEqualTo(1);
        verify(accountService).unfreeze(2L, new BigDecimal("1002.50"), "B1C4", "B1");
        verify(orderService).casTransit(any(TradeOrder.class), eq(OrderStateMachine.EXPIRED), any(TradeOrder.class), anyInt(), any());
    }

    @Test
    void skipOrderFilledOnReread() {
        TradeOrder scanned = buyOrder(OrderStateMachine.PENDING, "1000.00");
        TradeOrder reread = buyOrder(OrderStateMachine.FILLED, "0.00");
        stubQuoteCut();
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(scanned));
        when(tradeOrderMapper.selectByOrderNoForUpdate(any())).thenReturn(reread);

        SettlementResult result = service.run(D);

        assertThat(result.expiredOrders()).isZero();
        verifyNoInteractions(accountService, positionService);
        verify(orderService, never()).casTransit(any(TradeOrder.class), anyInt(), any(TradeOrder.class), anyInt(), any());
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

    @Test
    void expireUnfreezeConflictRetries() {
        TradeOrder order = buyOrder(OrderStateMachine.PENDING, "1000.00");
        addBuyToBook();
        stubQuoteCut();
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(tradeOrderMapper.selectByOrderNoForUpdate(any())).thenReturn(order);
        doThrow(new BizException(ErrorCode.SYSTEM_BUSY, "busy")).doNothing()
                .when(accountService).unfreeze(any(), any(), any(), any());

        SettlementResult result = service.run(D);

        assertThat(result.expiredOrders()).isEqualTo(1);
        verify(accountService, times(2)).unfreeze(2L, new BigDecimal("1000.00"), "B1C4", "B1");
        verify(orderService, times(1)).casTransit(any(TradeOrder.class), eq(OrderStateMachine.EXPIRED), any(TradeOrder.class), anyInt(), any());
        assertThat(book.contains("B1")).isFalse();
    }

    @Test
    void expireCasTransitConflictRetries() {
        TradeOrder order = buyOrder(OrderStateMachine.PENDING, "1000.00");
        stubQuoteCut();
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(tradeOrderMapper.selectByOrderNoForUpdate(any())).thenReturn(order);
        when(orderService.casTransit(any(TradeOrder.class), anyInt(), any(TradeOrder.class), anyInt(), any()))
                .thenReturn(false, true);

        SettlementResult result = service.run(D);

        assertThat(result.expiredOrders()).isEqualTo(1);
        verify(orderService, times(2)).casTransit(any(TradeOrder.class), eq(OrderStateMachine.EXPIRED), any(TradeOrder.class), anyInt(), any());
        verify(accountService, times(2)).unfreeze(2L, new BigDecimal("1000.00"), "B1C4", "B1");
    }

    @Test
    void expireExhaustsRetriesThrows() {
        TradeOrder order = buyOrder(OrderStateMachine.PENDING, "1000.00");
        addBuyToBook();
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(tradeOrderMapper.selectByOrderNoForUpdate(any())).thenReturn(order);
        doThrow(new BizException(ErrorCode.SYSTEM_BUSY, "busy"))
                .when(accountService).unfreeze(any(), any(), any(), any());

        Throwable thrown = catchThrowable(() -> service.run(D));

        assertThat(thrown).isInstanceOf(BizException.class);
        assertThat(((BizException) thrown).getErrorCode()).isEqualTo(ErrorCode.SYSTEM_BUSY);
        verify(accountService, times(3)).unfreeze(2L, new BigDecimal("1000.00"), "B1C4", "B1");
        assertThat(book.contains("B1")).isTrue();
        verify(batchMapper).markInterrupted(anyLong(), contains("并发冲突"));
        verify(batchMapper, never()).advanceStep(anyLong(), anyInt());
        verify(batchMapper, never()).finish(anyLong(), anyInt(), any());
    }
}