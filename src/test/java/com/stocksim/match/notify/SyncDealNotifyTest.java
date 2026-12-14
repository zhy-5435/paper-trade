package com.stocksim.match.notify;

import com.stocksim.account.mapper.FundFlowMapper;
import com.stocksim.account.service.AccountService;
import com.stocksim.common.BookingInvariantException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.properties.PerfProperties;
import com.stocksim.common.properties.TradeProperties;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.entity.DealOrderDaily;
import com.stocksim.match.entity.DealRecord;
import com.stocksim.match.mapper.DealOrderDailyMapper;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.match.service.DealBookingService;
import com.stocksim.match.service.DealBookingTaskService;
import com.stocksim.match.service.DealFactService;
import com.stocksim.mq.DealBookingFailureHandler;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.service.OrderService;
import com.stocksim.order.util.FeeCalculator;
import com.stocksim.order.util.OrderStateMachine;
import com.stocksim.position.service.PositionService;
import com.stocksim.position.mapper.PositionFlowMapper;
import com.stocksim.stock.service.QuoteService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class SyncDealNotifyTest {

    private static final String STOCK = "600000";
    private static final LocalDate TRADE_DATE = LocalDate.of(2026, 11, 13);

    @Mock
    private TradeOrderMapper tradeOrderMapper;
    @Mock
    private DealRecordMapper dealRecordMapper;
    @Mock
    private DealOrderDailyMapper dealOrderDailyMapper;
    @Mock
    private OrderService orderService;
    @Mock
    private AccountService accountService;
    @Mock
    private PositionService positionService;
    @Mock
    private QuoteService quoteService;
    @Mock
    private FundFlowMapper fundFlowMapper;
    @Mock
    private PositionFlowMapper positionFlowMapper;
    @Mock
    private DealBookingTaskService bookingTaskService;
    @Mock
    private DealBookingFailureHandler failureHandler;
    @Mock
    private TransactionOperations transactionOperations;

    private SyncDealNotify notify;

    @BeforeEach
    void setUp() {
        FeeCalculator feeCalculator = new FeeCalculator(new TradeProperties());
        DealBookingService bookingService = new DealBookingService(tradeOrderMapper, dealOrderDailyMapper,
                fundFlowMapper, positionFlowMapper, orderService, accountService, positionService, feeCalculator,
                bookingTaskService, new PerfProperties());
        DealFactService dealFactService = new DealFactService(dealRecordMapper, quoteService, bookingTaskService,
                tradeOrderMapper);
        notify = new SyncDealNotify(bookingService, dealFactService, failureHandler, bookingTaskService,
                transactionOperations);
        lenient().when(bookingTaskService.markFailedInCurrentTransaction(anyString(), anyBoolean(), anyString()))
                .thenReturn(true);
        doAnswer(invocation -> {
            Consumer<TransactionStatus> action = invocation.getArgument(0);
            action.accept(mock(TransactionStatus.class));
            return null;
        }).when(transactionOperations).executeWithoutResult(any());
        lenient().when(orderService.bookTransit(any(TradeOrder.class), anyLong(), any(), any(), any(), anyBoolean()))
                .thenReturn(new TradeOrder());
        lenient().when(tradeOrderMapper.touchOpenOrder(any())).thenReturn(1);
    }

    private TradeOrder buyOrder(long entrust, long matched, String frozen) {
        TradeOrder order = new TradeOrder();
        order.setId(1L);
        order.setOrderNo("B1");
        order.setUserId(1L);
        order.setStockCode(STOCK);
        order.setDirection(1);
        order.setEntrustPrice(new BigDecimal("10.10"));
        order.setEntrustQty(entrust);
        order.setMatchedQty(matched);
        order.setMatchedAmount(BigDecimal.ZERO);
        order.setFrozenAmount(new BigDecimal(frozen));
        order.setFrozenQty(0L);
        order.setFeeAmount(BigDecimal.ZERO);
        order.setStatus(OrderStateMachine.PENDING);
        order.setTradeDate(TRADE_DATE);
        order.setVersion(0);
        return order;
    }

    private TradeOrder sellOrder(long entrust, long matched, long frozenQty) {
        TradeOrder order = new TradeOrder();
        order.setId(2L);
        order.setOrderNo("S1");
        order.setUserId(2L);
        order.setStockCode(STOCK);
        order.setDirection(2);
        order.setEntrustPrice(new BigDecimal("9.90"));
        order.setEntrustQty(entrust);
        order.setMatchedQty(matched);
        order.setMatchedAmount(BigDecimal.ZERO);
        order.setFrozenAmount(BigDecimal.ZERO);
        order.setFrozenQty(frozenQty);
        order.setFeeAmount(BigDecimal.ZERO);
        order.setStatus(OrderStateMachine.PENDING);
        order.setTradeDate(TRADE_DATE);
        order.setVersion(0);
        return order;
    }

    private DealContext ctx(String price, long qty) {
        return new DealContext("D1", 1L, STOCK, new BigDecimal(price), qty, "B1", "S1", 1L, 2L);
    }

    private void orders(TradeOrder buy, TradeOrder sell) {
        lenient().when(tradeOrderMapper.selectByOrderNoAndUserIdForUpdate("B1", 1L)).thenReturn(buy);
        lenient().when(tradeOrderMapper.selectByOrderNoAndUserIdForUpdate("S1", 2L)).thenReturn(sell);
    }

    @Test
    void fullFillBuySideAccounting() {
        // §6.4 买方：成交 @9.90×100=990，佣金 5，扣款 990+佣金 5=995
        TradeOrder buy = buyOrder(100, 0, "1015.00");
        orders(buy, sellOrder(100, 0, 100));
        notify.onDeal(ctx("9.90", 100));

        ArgumentCaptor<DealRecord> record = ArgumentCaptor.forClass(DealRecord.class);
        verify(dealRecordMapper).insert(record.capture());
        assertThat(record.getValue().getDealNo()).isEqualTo("D1");
        assertThat(record.getValue().getDealPrice()).isEqualByComparingTo("9.90");
        assertThat(record.getValue().getDealQty()).isEqualTo(100);
        assertThat(record.getValue().getDealAmount()).isEqualByComparingTo("990.00");
        assertThat(record.getValue().getDealSeq()).isEqualTo(1);
        assertThat(record.getValue().getBuyerUserId()).isEqualTo(1L);
        assertThat(record.getValue().getSellerUserId()).isEqualTo(2L);

        verify(accountService).deduct(eq(1L), eq(new BigDecimal("990.00")), eq(new BigDecimal("1015.00")),
                eq("D1B5"), eq("D1"), anyList());
        verify(accountService).fee(eq(1L), eq(new BigDecimal("5.00")), eq("D1B7"), eq("D1"), anyList());
        verify(positionService).addOnBuy(eq(1L), eq(STOCK), eq(100L), eq(TRADE_DATE),
                eq(new BigDecimal("990.00")), eq(new BigDecimal("5.00")), eq(new BigDecimal("9.90")),
                eq("D1B1"), eq("D1"), anyList());

        verify(orderService).bookTransit(buy, 100L, new BigDecimal("990.00"), new BigDecimal("5.00"),
                new BigDecimal("1015.00"), true);
        verify(quoteService).accumulateDeal(STOCK, 100, new BigDecimal("990.00"));
    }

    @Test
    void fullFillSellSideAccounting() {
        // §6.4 卖方：入 990 −（佣金 5 + 印花税 0.50）= 984.50
        orders(buyOrder(100, 0, "1015.00"), sellOrder(100, 0, 100));
        notify.onDeal(ctx("9.90", 100));

        verify(positionService).reduceOnSell(eq(2L), eq(STOCK), eq(100L), eq(new BigDecimal("9.90")),
                eq("D1S2"), eq("D1"), anyList());
        verify(accountService).credit(eq(2L), eq(new BigDecimal("990.00")), eq("D1S6"), eq("D1"), anyList());
        verify(accountService).fee(eq(2L), eq(new BigDecimal("5.50")), eq("D1S7"), eq("D1"), anyList());
    }

    @Test
    void oddLotSellFeeCappedAtAmount() {
        // §6.2 卖 1 股 @5.00：佣金 5 + 印花税 0.00，按成交金额封顶 5.00，入账 0.00
        orders(buyOrder(1, 0, "5.00"), sellOrder(1, 0, 1));
        notify.onDeal(ctx("5.00", 1));

        verify(accountService).credit(eq(2L), eq(new BigDecimal("5.00")), eq("D1S6"), eq("D1"), anyList());
        verify(accountService).fee(eq(2L), eq(new BigDecimal("5.00")), eq("D1S7"), eq("D1"), anyList());
    }

    @Test
    void partialFillUnfreezesProportionally() {
        // §6.3 买 200@10.00 冻结 2005，部分成交 100@9.80 → 解冻 2005×100/200=1002.50
        TradeOrder buy = buyOrder(200, 0, "2005.00");
        orders(buy, sellOrder(100, 0, 100));
        notify.onDeal(ctx("9.80", 100));

        verify(accountService).deduct(eq(1L), eq(new BigDecimal("980.00")), eq(new BigDecimal("1002.50")),
                eq("D1B5"), eq("D1"), anyList());
        verify(orderService).bookTransit(buy, 100L, new BigDecimal("980.00"), new BigDecimal("0.25"),
                new BigDecimal("1002.50"), true);
    }

    @Test
    void lastFillUnfreezesExactRemainder() {
        // §6.3 剩余 100 股全部成交 → 解冻剩余精确值 1002.50，冻结零残留
        TradeOrder buy = buyOrder(200, 100, "1002.50");
        orders(buy, sellOrder(100, 0, 100));
        notify.onDeal(ctx("9.80", 100));

        verify(accountService).deduct(eq(1L), eq(new BigDecimal("980.00")), eq(new BigDecimal("1002.50")),
                eq("D1B5"), eq("D1"), anyList());
        verify(orderService).bookTransit(buy, 100L, new BigDecimal("980.00"), new BigDecimal("5.00"),
                new BigDecimal("1002.50"), true);
    }

    @Test
    void dailySummaryAccumulatesBothSides() {
        orders(buyOrder(100, 0, "1015.00"), sellOrder(100, 0, 100));
        notify.onDeal(ctx("9.90", 100));

        ArgumentCaptor<DealOrderDaily> daily = ArgumentCaptor.forClass(DealOrderDaily.class);
        verify(dealOrderDailyMapper, org.mockito.Mockito.times(2)).accumulate(daily.capture());
        DealOrderDaily buyDaily = daily.getAllValues().get(0);
        DealOrderDaily sellDaily = daily.getAllValues().get(1);
        assertThat(buyDaily.getUserId()).isEqualTo(1L);
        assertThat(buyDaily.getDealQty()).isEqualTo(100);
        assertThat(buyDaily.getDealAmount()).isEqualByComparingTo("990.00");
        assertThat(buyDaily.getFeeAmount()).isEqualByComparingTo("5.00");
        assertThat(buyDaily.getTradeDate()).isEqualTo(TRADE_DATE);
        assertThat(sellDaily.getUserId()).isEqualTo(2L);
        assertThat(sellDaily.getFeeAmount()).isEqualByComparingTo("5.50");
    }

    @Test
    void dailySummaryPassesIncrementsOnRepeatFill() {
        // FUN-03：日汇总不再先查后改，每笔成交按增量交给数据库原子累加
        TradeOrder buy = buyOrder(200, 100, "1002.50");
        buy.setMatchedAmount(new BigDecimal("980.00"));
        buy.setFeeAmount(new BigDecimal("0.25"));
        buy.setStatus(OrderStateMachine.PARTIAL_FILLED);
        orders(buy, sellOrder(100, 0, 100));
        notify.onDeal(ctx("9.80", 100));

        ArgumentCaptor<DealOrderDaily> daily = ArgumentCaptor.forClass(DealOrderDaily.class);
        verify(dealOrderDailyMapper, org.mockito.Mockito.times(2)).accumulate(daily.capture());
        DealOrderDaily buyDaily = daily.getAllValues().get(0);
        assertThat(buyDaily.getDealQty()).isEqualTo(100);
        assertThat(buyDaily.getDealAmount()).isEqualByComparingTo("980.00");
        assertThat(buyDaily.getFeeAmount()).isEqualByComparingTo("4.75");
        verify(dealOrderDailyMapper, org.mockito.Mockito.never()).selectOne(any());
        verify(dealOrderDailyMapper, org.mockito.Mockito.never()).updateById(any(DealOrderDaily.class));
    }

    @Test
    void orderInvariantFailureAlertsAndCommitsManualTaskWithoutRetry() {
        orders(buyOrder(100, 0, "1015.00"), sellOrder(100, 0, 100));
        when(orderService.bookTransit(any(TradeOrder.class), anyLong(), any(), any(), any(), anyBoolean()))
                .thenThrow(new BookingInvariantException("订单超撮"));
        when(failureHandler.handleInCurrentTransaction(eq("D1"), eq(true), any(BookingInvariantException.class)))
                .thenReturn(true);

        notify.onDeal(ctx("9.90", 100));

        verify(failureHandler).handleInCurrentTransaction(eq("D1"), eq(true), any(BookingInvariantException.class));
        verify(bookingTaskService).markFailedInCurrentTransaction(eq("D1"), eq(false), anyString());
        verify(failureHandler, never()).handle(any(), anyBoolean(), any());
        verify(accountService, never()).credit(anyLong(), any(), any(), any(), anyList());
    }

    @Test
    void closedOrderAlertsAndCommitsManualTaskWithoutRetry() {
        TradeOrder filled = buyOrder(100, 100, "0.00");
        filled.setStatus(OrderStateMachine.FILLED);
        orders(filled, sellOrder(100, 0, 100));
        when(failureHandler.handleInCurrentTransaction(eq("D1"), eq(true), any(BookingInvariantException.class)))
                .thenReturn(true);

        notify.onDeal(ctx("9.90", 100));

        verify(failureHandler).handleInCurrentTransaction(eq("D1"), eq(true), any(BookingInvariantException.class));
        verify(positionService, never()).reduceOnSell(anyLong(), any(), anyLong(), any(), any(), any(), anyList());
    }

    @Test
    void insufficientRemainQtyAlertsAndCommitsManualTaskWithoutRetry() {
        orders(buyOrder(100, 0, "1015.00"), sellOrder(100, 0, 100));
        when(failureHandler.handleInCurrentTransaction(eq("D1"), eq(true), any(BookingInvariantException.class)))
                .thenReturn(true);

        notify.onDeal(ctx("9.90", 200));

        verify(failureHandler).handleInCurrentTransaction(eq("D1"), eq(true), any(BookingInvariantException.class));
        verify(accountService, never()).deduct(anyLong(), any(), any(), any(), any(), anyList());
    }

    @Test
    void bookedSideDuplicateContinuesCounterpartWithoutManualFailure() {
        TradeOrder filled = buyOrder(100, 100, "0.00");
        filled.setStatus(OrderStateMachine.FILLED);
        orders(filled, sellOrder(100, 0, 100));
        when(bookingTaskService.isBooked("D1", true)).thenReturn(true);

        notify.onDeal(ctx("9.90", 100));

        verify(failureHandler, never()).handleInCurrentTransaction(any(), anyBoolean(), any());
        verify(bookingTaskService, never()).markFailedInCurrentTransaction(anyString(), anyBoolean(), anyString());
        verify(accountService).credit(eq(2L), eq(new BigDecimal("990.00")), eq("D1S6"), eq("D1"), anyList());
    }

    @Test
    void bookedCounterpartRemainsBookedWhenOtherSideFails() {
        orders(buyOrder(100, 0, "1015.00"), sellOrder(100, 0, 100));
        when(orderService.bookTransit(any(TradeOrder.class), anyLong(), any(), any(), any(), anyBoolean()))
                .thenReturn(new TradeOrder())
                .thenThrow(new BookingInvariantException("卖方冻结不足"));
        when(failureHandler.handleInCurrentTransaction(eq("D1"), eq(false), any(BookingInvariantException.class)))
                .thenReturn(true);
        when(bookingTaskService.isBooked("D1", false)).thenReturn(false);
        when(bookingTaskService.isBooked("D1", true)).thenReturn(true);

        notify.onDeal(ctx("9.90", 100));

        verify(failureHandler).handleInCurrentTransaction(eq("D1"), eq(false), any(BookingInvariantException.class));
        verify(bookingTaskService, never()).markFailedInCurrentTransaction(eq("D1"), eq(true), anyString());
        verify(accountService).deduct(eq(1L), eq(new BigDecimal("990.00")), eq(new BigDecimal("1015.00")),
                eq("D1B5"), eq("D1"), anyList());
    }

    @Test
    void counterpartManualTaskUpdateFailureStillPropagatesAndRollsBack() {
        orders(buyOrder(100, 0, "1015.00"), sellOrder(100, 0, 100));
        when(orderService.bookTransit(any(TradeOrder.class), anyLong(), any(), any(), any(), anyBoolean()))
                .thenThrow(new BookingInvariantException("订单超撮"));
        when(failureHandler.handleInCurrentTransaction(eq("D1"), eq(true), any(BookingInvariantException.class)))
                .thenReturn(true);
        when(bookingTaskService.markFailedInCurrentTransaction(eq("D1"), eq(false), anyString())).thenReturn(false);

        assertThatThrownBy(() -> notify.onDeal(ctx("9.90", 100)))
                .isInstanceOf(BookingInvariantException.class);
    }

    @Test
    void manualTaskUpdateFailureStillPropagatesAndRollsBack() {
        orders(buyOrder(100, 0, "1015.00"), sellOrder(100, 0, 100));
        when(orderService.bookTransit(any(TradeOrder.class), anyLong(), any(), any(), any(), anyBoolean()))
                .thenThrow(new BookingInvariantException("订单超撮"));
        when(failureHandler.handleInCurrentTransaction(eq("D1"), eq(true), any(BookingInvariantException.class)))
                .thenReturn(false);

        assertThatThrownBy(() -> notify.onDeal(ctx("9.90", 100)))
                .isInstanceOfSatisfying(BookingInvariantException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.SYSTEM_BUSY));
    }
}