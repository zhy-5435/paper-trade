package com.stocksim.match.service;

import com.stocksim.account.entity.FundFlow;
import com.stocksim.account.mapper.FundFlowMapper;
import com.stocksim.common.BookingInvariantException;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.engine.MatchStats;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.match.entity.DealOrderDaily;
import com.stocksim.match.mapper.DealOrderDailyMapper;
import com.stocksim.mq.DealBookingFailureHandler;
import com.stocksim.order.entity.OrderStatusLog;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.OrderStatusLogMapper;
import com.stocksim.position.entity.PositionFlow;
import com.stocksim.position.mapper.PositionFlowMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DealBookingBatchServiceTest {

    @Mock
    private DealBookingService bookingService;
    @Mock
    private DealBookingTaskService taskService;
    @Mock
    private DealBookingFailureHandler failureHandler;
    @Mock
    private FundFlowMapper fundFlowMapper;
    @Mock
    private PositionFlowMapper positionFlowMapper;
    @Mock
    private OrderStatusLogMapper orderStatusLogMapper;
    @Mock
    private DealOrderDailyMapper dealOrderDailyMapper;
    @Mock
    private MatchStats stats;

    private DealBookingBatchService service;

    @BeforeEach
    void setUp() {
        service = new DealBookingBatchService(bookingService, taskService, failureHandler, fundFlowMapper,
                positionFlowMapper, orderStatusLogMapper, dealOrderDailyMapper,
                immediateTransaction(), immediateTransaction(), stats);
        when(bookingService.requireOpenOrder(anyString(), anyLong()))
                .thenAnswer(invocation -> order(invocation.getArgument(0), invocation.getArgument(1),
                        LocalDate.of(2026, 12, 11)));
    }

    @Test
    void booksSidesInDealSeqOrderWithinSameOrder() {
        List<DealContext> deals = List.of(
                deal("D2", 2L, "B1", 10L, "S2", 20L),
                deal("D1", 1L, "B1", 10L, "S1", 20L));
        when(taskService.findByDealNos(any())).thenReturn(List.of(
                task("D2", DealBookingTask.SIDE_BUY, DealBookingTask.STATUS_PENDING),
                task("D2", DealBookingTask.SIDE_SELL, DealBookingTask.STATUS_PENDING),
                task("D1", DealBookingTask.SIDE_BUY, DealBookingTask.STATUS_PENDING),
                task("D1", DealBookingTask.SIDE_SELL, DealBookingTask.STATUS_PENDING)));

        service.bookBatch(deals);

        var inOrder = inOrder(bookingService);
        inOrder.verify(bookingService).bookBuy(argThat(argThatDeal("D1")), any(TradeOrder.class),
                anyList(), anyList(), anyList(), anyList());
        inOrder.verify(bookingService).bookBuy(argThat(argThatDeal("D2")), any(TradeOrder.class),
                anyList(), anyList(), anyList(), anyList());
        verify(taskService).markBookedBatch(argThat(tasks -> tasks.size() == 4));
        verify(stats, org.mockito.Mockito.times(4)).recordBookingCommitted(anyString(), anyInt());
    }

    @Test
    void deterministicSideFailureRollsBackOnlyThatSide() {
        List<DealContext> deals = List.of(deal("D1", 1L, "B1", 10L, "S1", 20L));
        when(taskService.findByDealNos(any())).thenReturn(List.of(
                task("D1", DealBookingTask.SIDE_BUY, DealBookingTask.STATUS_PENDING),
                task("D1", DealBookingTask.SIDE_SELL, DealBookingTask.STATUS_PENDING)));
        doThrow(new BookingInvariantException("余额不足")).when(bookingService)
                .bookSell(any(), any(), anyList(), anyList(), anyList(), anyList());
        when(failureHandler.handleInCurrentTransaction(anyString(), anyBoolean(), any())).thenReturn(true);

        service.bookBatch(deals);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DealBookingTask>> booked = ArgumentCaptor.forClass(List.class);
        verify(taskService).markBookedBatch(booked.capture());
        assertThat(booked.getValue()).extracting(DealBookingTask::getSide)
                .containsExactly(DealBookingTask.SIDE_BUY);
        verify(stats).bookingSide("failed");
        verify(stats).bookingSide("success");
    }

    @Test
    void retryableFailureRethrowsSoBatchRollsBack() {
        List<DealContext> deals = List.of(deal("D1", 1L, "B1", 10L, "S1", 20L));
        when(taskService.findByDealNos(any())).thenReturn(List.of(
                task("D1", DealBookingTask.SIDE_BUY, DealBookingTask.STATUS_PENDING)));
        doThrow(new IllegalStateException("连接抖动")).when(bookingService)
                .bookBuy(any(), any(TradeOrder.class), anyList(), anyList(), anyList(), anyList());
        when(failureHandler.handleInCurrentTransaction(anyString(), anyBoolean(), any())).thenReturn(false);

        assertThatThrownBy(() -> service.bookBatch(deals)).isInstanceOf(IllegalStateException.class);
        verify(taskService, never()).markBookedBatch(anyList());
        verify(fundFlowMapper, never()).insertBatch(anyList());
    }

    @Test
    void skipsBookedSideAndCountsIdempotentSkip() {
        List<DealContext> deals = List.of(deal("D1", 1L, "B1", 10L, "S1", 20L));
        when(taskService.findByDealNos(any())).thenReturn(List.of(
                task("D1", DealBookingTask.SIDE_BUY, DealBookingTask.STATUS_BOOKED),
                task("D1", DealBookingTask.SIDE_SELL, DealBookingTask.STATUS_PENDING)));

        service.bookBatch(deals);

        verify(bookingService, never()).bookBuy(any(DealContext.class), any(TradeOrder.class),
                anyList(), anyList(), anyList(), anyList());
        verify(bookingService).bookSell(any(DealContext.class), any(TradeOrder.class),
                anyList(), anyList(), anyList(), anyList());
        verify(stats).bookingSide("skipped");
        verify(taskService).markBookedBatch(argThat(tasks -> tasks.size() == 1));
    }

    @Test
    void aggregatesDailyDeltasBeforeMultiRowUpsert() {
        LocalDate date = LocalDate.of(2026, 12, 11);
        when(taskService.findByDealNos(any())).thenReturn(List.of(
                task("D1", DealBookingTask.SIDE_BUY, DealBookingTask.STATUS_PENDING),
                task("D2", DealBookingTask.SIDE_BUY, DealBookingTask.STATUS_PENDING),
                task("D1", DealBookingTask.SIDE_SELL, DealBookingTask.STATUS_BOOKED),
                task("D2", DealBookingTask.SIDE_SELL, DealBookingTask.STATUS_BOOKED)));
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            List<DealOrderDaily> deltas = invocation.getArgument(5);
            deltas.add(daily("B1", 10L, date, 100L, "1000.00", "5.00"));
            return null;
        }).when(bookingService).bookBuy(any(), any(TradeOrder.class), anyList(), anyList(), anyList(), anyList());

        service.bookBatch(List.of(deal("D1", 1L, "B1", 10L, "S1", 20L), deal("D2", 2L, "B1", 10L, "S2", 21L)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DealOrderDaily>> captor = ArgumentCaptor.forClass(List.class);
        verify(dealOrderDailyMapper).accumulateBatch(captor.capture());
        assertThat(captor.getValue()).hasSize(1);
        DealOrderDaily aggregated = captor.getValue().get(0);
        assertThat(aggregated.getDealQty()).isEqualTo(200L);
        assertThat(aggregated.getDealAmount()).isEqualByComparingTo("2000.00");
        assertThat(aggregated.getFeeAmount()).isEqualByComparingTo("10.00");
    }

    @Test
    void collectsStatusLogsIntoOneMultiRowInsert() {
        when(taskService.findByDealNos(any())).thenReturn(List.of(
                task("D1", DealBookingTask.SIDE_BUY, DealBookingTask.STATUS_PENDING),
                task("D1", DealBookingTask.SIDE_SELL, DealBookingTask.STATUS_BOOKED)));
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            List<OrderStatusLog> logs = invocation.getArgument(4);
            OrderStatusLog log = new OrderStatusLog();
            log.setId(1L);
            log.setOrderNo("B1");
            logs.add(log);
            return null;
        }).when(bookingService).bookBuy(any(), any(TradeOrder.class), anyList(), anyList(), anyList(), anyList());

        service.bookBatch(List.of(deal("D1", 1L, "B1", 10L, "S1", 20L)));

        verify(orderStatusLogMapper).insertBatch(argThat(logs -> logs.size() == 1));
    }

    private static org.mockito.ArgumentMatcher<DealContext> argThatDeal(String dealNo) {
        return ctx -> ctx != null && dealNo.equals(ctx.dealNo());
    }

    private static DealContext deal(String dealNo, long seq, String buyOrder, long buyer, String sellOrder, long seller) {
        return new DealContext(dealNo, seq, "600000", new BigDecimal("10.00"), 100,
                buyOrder, sellOrder, buyer, seller);
    }

    private static DealBookingTask task(String dealNo, int side, int status) {
        DealBookingTask task = new DealBookingTask();
        task.setDealNo(dealNo);
        task.setSide(side);
        task.setStatus(status);
        return task;
    }

    private static TradeOrder order(String orderNo, long userId, LocalDate tradeDate) {
        TradeOrder order = new TradeOrder();
        order.setOrderNo(orderNo);
        order.setUserId(userId);
        order.setTradeDate(tradeDate);
        order.setStatus(1);
        order.setEntrustQty(1000L);
        order.setMatchedQty(0L);
        order.setMatchedAmount(BigDecimal.ZERO);
        order.setFeeAmount(BigDecimal.ZERO);
        order.setFrozenAmount(new BigDecimal("10000.00"));
        return order;
    }

    private static DealOrderDaily daily(String orderNo, long userId, LocalDate date, long qty,
                                        String amount, String fee) {
        DealOrderDaily daily = new DealOrderDaily();
        daily.setOrderNo(orderNo);
        daily.setUserId(userId);
        daily.setTradeDate(date);
        daily.setDealQty(qty);
        daily.setDealAmount(new BigDecimal(amount));
        daily.setFeeAmount(new BigDecimal(fee));
        return daily;
    }

    /** 直接执行回调并模拟事务同步上下文；侧级失败由调用方 sink 丢弃而非保存点模拟 */
    private static TransactionOperations immediateTransaction() {
        return new TransactionOperations() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                boolean owner = !TransactionSynchronizationManager.isSynchronizationActive();
                if (owner) {
                    TransactionSynchronizationManager.initSynchronization();
                }
                try {
                    TransactionStatus status = new SimpleTransactionStatus();
                    return action.doInTransaction(status);
                } finally {
                    if (owner) {
                        TransactionSynchronizationManager.clearSynchronization();
                    }
                }
            }
        };
    }

}
