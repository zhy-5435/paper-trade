package com.stocksim.match.service;

import com.stocksim.account.mapper.FundFlowMapper;
import com.stocksim.account.service.AccountService;
import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.properties.TradeProperties;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.entity.DealOrderDaily;
import com.stocksim.match.mapper.DealOrderDailyMapper;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.service.OrderService;
import com.stocksim.order.util.FeeCalculator;
import com.stocksim.order.util.OrderStateMachine;
import com.stocksim.position.service.PositionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DealBookingServiceTest {

    private static final String STOCK = "600000";
    private static final LocalDate TRADE_DATE = LocalDate.of(2026, 11, 17);

    @Mock
    private TradeOrderMapper tradeOrderMapper;
    @Mock
    private DealOrderDailyMapper dealOrderDailyMapper;
    @Mock
    private FundFlowMapper fundFlowMapper;
    @Mock
    private OrderService orderService;
    @Mock
    private AccountService accountService;
    @Mock
    private PositionService positionService;
    @Mock
    private DealBookingTaskService bookingTaskService;

    private DealBookingService service;

    @BeforeEach
    void setUp() {
        service = new DealBookingService(tradeOrderMapper, dealOrderDailyMapper, fundFlowMapper,
                orderService, accountService, positionService, new FeeCalculator(new TradeProperties()),
                bookingTaskService);
        lenient().when(fundFlowMapper.selectCount(any())).thenReturn(0L);
        lenient().when(orderService.casTransit(any(TradeOrder.class), anyInt(), any(TradeOrder.class), anyInt(), any()))
                .thenReturn(true);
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

    private TradeOrder buyOrderAfterFirstFill(String frozen, String matchedAmount, String feeAmount) {
        TradeOrder order = buyOrder(200, 100, frozen);
        order.setMatchedAmount(new BigDecimal(matchedAmount));
        order.setFeeAmount(new BigDecimal(feeAmount));
        order.setStatus(OrderStateMachine.PARTIAL_FILLED);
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
        return ctx("D1", price, qty);
    }

    private DealContext ctx(String dealNo, String price, long qty) {
        return new DealContext(dealNo, 1L, STOCK, new BigDecimal(price), qty, "B1", "S1", 1L, 2L);
    }

    @Test
    void consumeBuyAlreadyBookedAcksWithoutBooking() {
        // Q5 幂等前置：B5 流水存在 → 直接 ACK，不触碰订单/账户/持仓（终态重放不误入死信）
        when(fundFlowMapper.selectCount(any())).thenReturn(1L);
        service.consumeBuy(ctx("9.90", 100));
        verifyNoInteractions(tradeOrderMapper, accountService, positionService, orderService, dealOrderDailyMapper);
    }

    @Test
    void consumeSellAlreadyBookedAcksWithoutBooking() {
        when(fundFlowMapper.selectCount(any())).thenReturn(1L);
        service.consumeSell(ctx("9.90", 100));
        verifyNoInteractions(tradeOrderMapper, accountService, positionService, orderService, dealOrderDailyMapper);
    }

    @Test
    void consumeBuyTerminalOrderNotBookedThrowsConflict() {
        // 幂等前置漏网（无流水）+ 终态订单 → requireOpenOrder 防御抛 MATCH_CONFLICT
        TradeOrder filled = buyOrder(100, 100, "0.00");
        filled.setStatus(OrderStateMachine.FILLED);
        when(tradeOrderMapper.selectOne(any())).thenReturn(filled);
        assertThatThrownBy(() -> service.consumeBuy(ctx("9.90", 100)))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.MATCH_CONFLICT));
        verifyNoInteractions(accountService, positionService);
    }

    @Test
    void consumeBuyFullFillNumeric() {
        // §6.3 买方：成交 @9.90×100=990，扣款 990 + 佣金 5，解冻全部 1015，持仓 100
        TradeOrder buy = buyOrder(100, 0, "1015.00");
        when(tradeOrderMapper.selectOne(any())).thenReturn(buy);
        service.consumeBuy(ctx("9.90", 100));

        verify(accountService).deduct(eq(1L), eq(new BigDecimal("990.00")), eq(new BigDecimal("1015.00")),
                eq("D1B5"), eq("D1"));
        verify(accountService).fee(eq(1L), eq(new BigDecimal("5.00")), eq("D1B7"), eq("D1"));
        verify(positionService).addOnBuy(eq(1L), eq(STOCK), eq(100L), eq(TRADE_DATE),
                eq(new BigDecimal("990.00")), eq(new BigDecimal("5.00")), eq(new BigDecimal("9.90")),
                eq("D1B1"), eq("D1"));
        ArgumentCaptor<TradeOrder> update = ArgumentCaptor.forClass(TradeOrder.class);
        verify(orderService).casTransit(eq(buy), eq(OrderStateMachine.FILLED), update.capture(), eq(1), isNull());
        assertThat(update.getValue().getMatchedQty()).isEqualTo(100);
        assertThat(update.getValue().getFrozenAmount()).isEqualByComparingTo("0.00");
        verify(bookingTaskService).markBooked("D1", true);
    }

    @Test
    void consumeSellFullFillNumeric() {
        // §6.3 卖方：入 990 −（佣金 5 + 印花税 0.50）= 984.50，减仓解冻 100
        TradeOrder sell = sellOrder(100, 0, 100);
        when(tradeOrderMapper.selectOne(any())).thenReturn(sell);
        service.consumeSell(ctx("9.90", 100));

        verify(positionService).reduceOnSell(eq(2L), eq(STOCK), eq(100L), eq(new BigDecimal("9.90")),
                eq("D1S2"), eq("D1"));
        verify(accountService).credit(eq(2L), eq(new BigDecimal("990.00")), eq("D1S6"), eq("D1"));
        verify(accountService).fee(eq(2L), eq(new BigDecimal("5.50")), eq("D1S7"), eq("D1"));
        ArgumentCaptor<TradeOrder> update = ArgumentCaptor.forClass(TradeOrder.class);
        verify(orderService).casTransit(eq(sell), eq(OrderStateMachine.FILLED), update.capture(), eq(1), isNull());
        assertThat(update.getValue().getFrozenQty()).isZero();
        verify(bookingTaskService).markBooked("D1", false);
    }

    @Test
    void bookBuyPartialUnfreezesProportionally() {
        // §6.2 买 200@10.00 冻结 2005，部分成交 100@9.80 → 解冻 2005×100/200=1002.50
        TradeOrder buy = buyOrder(200, 0, "2005.00");
        service.bookBuy(ctx("9.80", 100), buy);
        verify(accountService).deduct(eq(1L), eq(new BigDecimal("980.00")), eq(new BigDecimal("1002.50")),
                eq("D1B5"), eq("D1"));
        ArgumentCaptor<TradeOrder> update = ArgumentCaptor.forClass(TradeOrder.class);
        verify(orderService).casTransit(eq(buy), eq(OrderStateMachine.PARTIAL_FILLED), update.capture(), eq(1), isNull());
        assertThat(update.getValue().getFrozenAmount()).isEqualByComparingTo("1002.50");
        // FUN-01：非末笔只按累计金额费率计收，不触发最低佣金
        verify(accountService).fee(eq(1L), eq(new BigDecimal("0.25")), eq("D1B7"), eq("D1"));
    }

    @Test
    void bookBuySplitFillChargesWholeOrderCommissionOnce() {
        // FUN-01 复现算例：买 200@10 冻结 2005，分两笔各 100 股成交
        // 首笔按累计 1000 费率收 0.25（解冻含佣金预留份额，余额不击穿冻结），末笔补足 4.75，整单佣金恰 5.00
        TradeOrder first = buyOrder(200, 0, "2005.00");
        service.bookBuy(ctx("D1", "10.00", 100), first);
        TradeOrder second = buyOrderAfterFirstFill("1002.50", "1000.00", "0.25");
        service.bookBuy(ctx("D2", "10.00", 100), second);

        verify(accountService).fee(eq(1L), eq(new BigDecimal("0.25")), eq("D1B7"), eq("D1"));
        verify(accountService).fee(eq(1L), eq(new BigDecimal("4.75")), eq("D2B7"), eq("D2"));
        ArgumentCaptor<TradeOrder> updates = ArgumentCaptor.forClass(TradeOrder.class);
        verify(orderService, org.mockito.Mockito.times(2))
                .casTransit(any(TradeOrder.class), anyInt(), updates.capture(), eq(1), isNull());
        assertThat(updates.getAllValues().get(1).getFeeAmount()).isEqualByComparingTo("5.00");
    }

    @Test
    void bookSellSplitFillChargesWholeOrderFeeOnce() {
        // 卖 200@9.90 分两笔：首笔 0.25 佣金 + 0.50 印花，末笔整单费用 5.99 补齐差额
        TradeOrder first = sellOrder(200, 0, 200);
        service.bookSell(ctx("S1", "9.90", 100), first);
        TradeOrder second = sellOrder(200, 100, 100);
        second.setMatchedAmount(new BigDecimal("990.00"));
        second.setFeeAmount(new BigDecimal("0.75"));
        second.setStatus(OrderStateMachine.PARTIAL_FILLED);
        service.bookSell(ctx("S2", "9.90", 100), second);

        verify(accountService).fee(eq(2L), eq(new BigDecimal("0.75")), eq("S1S7"), eq("S1"));
        verify(accountService).fee(eq(2L), eq(new BigDecimal("5.24")), eq("S2S7"), eq("S2"));
    }

    @Test
    void bookBuyLastFillUnfreezesExactRemainder() {
        // §6.3 剩余 100 股全部成交 → 解冻剩余精确值 1002.50，冻结零残留；佣金补足至整单 5.00
        TradeOrder buy = buyOrderAfterFirstFill("1002.50", "980.00", "0.25");
        service.bookBuy(ctx("D2", "9.80", 100), buy);
        verify(accountService).deduct(eq(1L), eq(new BigDecimal("980.00")), eq(new BigDecimal("1002.50")),
                eq("D2B5"), eq("D2"));
        verify(accountService).fee(eq(1L), eq(new BigDecimal("4.75")), eq("D2B7"), eq("D2"));
        ArgumentCaptor<TradeOrder> update = ArgumentCaptor.forClass(TradeOrder.class);
        verify(orderService).casTransit(eq(buy), eq(OrderStateMachine.FILLED), update.capture(), eq(1), isNull());
        assertThat(update.getValue().getFrozenAmount()).isEqualByComparingTo("0.00");
    }

    @Test
    void bookSellOddLotFeeCappedAtAmount() {
        // §6.2 卖 1 股 @5.00：佣金 5 + 印花税 0.00 按成交金额封顶 5.00，入账 0.00
        TradeOrder sell = sellOrder(1, 0, 1);
        service.bookSell(ctx("5.00", 1), sell);
        verify(accountService).credit(eq(2L), eq(new BigDecimal("5.00")), eq("D1S6"), eq("D1"));
        verify(accountService).fee(eq(2L), eq(new BigDecimal("5.00")), eq("D1S7"), eq("D1"));
    }

    @Test
    void bookBuyCasConflictThrowsMatchConflict() {
        TradeOrder buy = buyOrder(100, 0, "1015.00");
        when(orderService.casTransit(any(TradeOrder.class), anyInt(), any(TradeOrder.class), anyInt(), any()))
                .thenReturn(false);
        assertThatThrownBy(() -> service.bookBuy(ctx("9.90", 100), buy))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.MATCH_CONFLICT));
    }

    @Test
    void bookBuyInsufficientRemainThrowsMatchConflict() {
        TradeOrder buy = buyOrder(100, 0, "1015.00");
        assertThatThrownBy(() -> service.bookBuy(ctx("9.90", 200), buy))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.MATCH_CONFLICT));
        verifyNoInteractions(accountService, positionService);
    }

    @Test
    void bookBuyAccumulatesDailyAtomically() {
        // FUN-03：日汇总走 INSERT ... ON DUPLICATE KEY UPDATE 增量累加，无读-改-写
        TradeOrder buy = buyOrder(100, 0, "1015.00");
        service.bookBuy(ctx("9.90", 100), buy);
        ArgumentCaptor<DealOrderDaily> daily = ArgumentCaptor.forClass(DealOrderDaily.class);
        verify(dealOrderDailyMapper).accumulate(daily.capture());
        assertThat(daily.getValue().getId()).isNotNull();
        assertThat(daily.getValue().getUserId()).isEqualTo(1L);
        assertThat(daily.getValue().getOrderNo()).isEqualTo("B1");
        assertThat(daily.getValue().getDealQty()).isEqualTo(100);
        assertThat(daily.getValue().getDealAmount()).isEqualByComparingTo("990.00");
        assertThat(daily.getValue().getFeeAmount()).isEqualByComparingTo("5.00");
        assertThat(daily.getValue().getTradeDate()).isEqualTo(TRADE_DATE);
        verify(dealOrderDailyMapper, never()).selectOne(any());
        verify(dealOrderDailyMapper, never()).updateById(any(DealOrderDaily.class));
    }
}