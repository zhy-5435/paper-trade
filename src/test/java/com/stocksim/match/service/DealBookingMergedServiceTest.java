package com.stocksim.match.service;

import com.stocksim.account.mapper.UserAccountMapper;
import com.stocksim.common.BookingInvariantException;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.mq.DealBookingFailureHandler;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.position.mapper.UserPositionMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionOperations;

import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DealBookingMergedServiceTest {

    private static final String STOCK = "600000";
    private static final String DEAL = "D1";

    @Mock
    private DealBookingService bookingService;
    @Mock
    private DealBookingTaskService taskService;
    @Mock
    private DealBookingFailureHandler failureHandler;
    @Mock
    private TradeOrderMapper tradeOrderMapper;
    @Mock
    private UserAccountMapper userAccountMapper;
    @Mock
    private UserPositionMapper userPositionMapper;
    @Mock
    private TransactionOperations mergedTransaction;
    @Mock
    private TransactionOperations sideTransaction;

    private DealBookingMergedService service;
    private TradeOrder buy;
    private TradeOrder sell;

    @BeforeEach
    void setUp() {
        service = new DealBookingMergedService(bookingService, taskService, failureHandler, tradeOrderMapper,
                userAccountMapper, userPositionMapper, mergedTransaction, sideTransaction);
        buy = order("B1", 1L);
        sell = order("S1", 2L);
        execute(mergedTransaction);
        execute(sideTransaction);
        lenient().when(bookingService.alreadyBooked(anyString(), anyBoolean())).thenReturn(false);
        lenient().when(taskService.find(anyString(), anyBoolean()))
                .thenAnswer(inv -> task((Boolean) inv.getArgument(1), DealBookingTask.STATUS_PENDING));
        lenient().when(bookingService.requireOpenOrder("B1", 1L)).thenReturn(buy);
        lenient().when(bookingService.requireOpenOrder("S1", 2L)).thenReturn(sell);
    }

    @Test
    void booksBothSidesAfterOrderingLocksByUserId() {
        service.bookBoth(context());

        InOrder inOrder = inOrder(tradeOrderMapper, userAccountMapper, userPositionMapper);
        inOrder.verify(tradeOrderMapper).selectByOrderNoAndUserIdForUpdate("B1", 1L);
        inOrder.verify(tradeOrderMapper).selectByOrderNoAndUserIdForUpdate("S1", 2L);
        inOrder.verify(userAccountMapper).selectByUserIdForUpdate(1L);
        inOrder.verify(userAccountMapper).selectByUserIdForUpdate(2L);
        inOrder.verify(userPositionMapper).selectByUserStockForUpdate(1L, STOCK);
        inOrder.verify(userPositionMapper).selectByUserStockForUpdate(2L, STOCK);

        verify(bookingService).bookBuy(eq(context()), eq(buy), anyList(), anyList());
        verify(bookingService).bookSell(eq(context()), eq(sell), anyList(), anyList());
        verify(bookingService, times(2)).insertFlows(anyList(), anyList());
        verify(taskService).markBooked(DEAL, true);
        verify(taskService).markBooked(DEAL, false);
    }

    @Test
    void skipsSideAlreadyMarkedFailed() {
        when(taskService.find(DEAL, true)).thenReturn(task(true, DealBookingTask.STATUS_FAILED));

        service.bookBoth(context());

        verify(bookingService, never()).bookBuy(any(), any(), anyList(), anyList());
        verify(bookingService).bookSell(eq(context()), eq(sell), anyList(), anyList());
        verify(userAccountMapper, never()).selectByUserIdForUpdate(1L);
        verify(taskService, never()).markBooked(DEAL, true);
        verify(taskService).markBooked(DEAL, false);
    }

    @Test
    void skipsSideWhoseFlowAlreadyExists() {
        when(bookingService.alreadyBooked(DEAL, true)).thenReturn(true);

        service.bookBoth(context());

        verify(bookingService, never()).bookBuy(any(), any(), anyList(), anyList());
        verify(bookingService).bookSell(eq(context()), eq(sell), anyList(), anyList());
        verify(taskService).markBooked(DEAL, false);
    }

    @Test
    void acksWithoutTransactionWhenBothSidesSettled() {
        when(bookingService.alreadyBooked(anyString(), anyBoolean())).thenReturn(true);

        service.bookBoth(context());

        verifyNoInteractions(mergedTransaction, tradeOrderMapper, userAccountMapper, userPositionMapper);
    }

    @Test
    void deterministicSideFailureMarksFailedAndBooksOtherSide() {
        AtomicInteger calls = new AtomicInteger();
        doAnswer(inv -> runOrFail(inv, calls, true)).when(sideTransaction).executeWithoutResult(any());
        when(failureHandler.handleInCurrentTransaction(eq(DEAL), eq(true), any())).thenReturn(true);

        service.bookBoth(context());

        verify(failureHandler).handleInCurrentTransaction(eq(DEAL), eq(true), any());
        verify(bookingService, never()).bookBuy(any(), any(), anyList(), anyList());
        verify(bookingService).bookSell(eq(context()), eq(sell), anyList(), anyList());
        verify(taskService).markBooked(DEAL, false);
        verify(taskService, never()).markBooked(DEAL, true);
    }

    @Test
    void nonDeterministicSideFailurePropagatesForMqRetry() {
        AtomicInteger calls = new AtomicInteger();
        doAnswer(inv -> runOrFail(inv, calls, false)).when(sideTransaction).executeWithoutResult(any());

        assertThatThrownBy(() -> service.bookBoth(context()))
                .isInstanceOf(IllegalStateException.class);
        verify(taskService, never()).markBooked(DEAL, true);
        verify(taskService, never()).markBooked(DEAL, false);
    }

    private Object runOrFail(org.mockito.invocation.InvocationOnMock invocation, AtomicInteger calls,
                             boolean deterministic) {
        if (calls.getAndIncrement() == 0) {
            throw deterministic
                    ? new BookingInvariantException("买方确定性失败")
                    : new IllegalStateException("临时故障");
        }
        Consumer<TransactionStatus> action = invocation.getArgument(0);
        action.accept(mock(TransactionStatus.class));
        return null;
    }

    private static void execute(TransactionOperations operations) {
        doAnswer(invocation -> {
            Consumer<TransactionStatus> action = invocation.getArgument(0);
            action.accept(mock(TransactionStatus.class));
            return null;
        }).when(operations).executeWithoutResult(any());
    }

    private static TradeOrder order(String orderNo, Long userId) {
        TradeOrder order = new TradeOrder();
        order.setOrderNo(orderNo);
        order.setUserId(userId);
        order.setStockCode(STOCK);
        order.setEntrustQty(100L);
        order.setMatchedQty(0L);
        order.setMatchedAmount(BigDecimal.ZERO);
        order.setTradeDate(java.time.LocalDate.of(2026, 11, 28));
        return order;
    }

    private static DealBookingTask task(boolean buy, int status) {
        DealBookingTask task = new DealBookingTask();
        task.setDealNo(DEAL);
        task.setSide(buy ? DealBookingTask.SIDE_BUY : DealBookingTask.SIDE_SELL);
        task.setStatus(status);
        return task;
    }

    private static DealContext context() {
        return new DealContext(DEAL, 1L, STOCK, new BigDecimal("10.00"), 100, "B1", "S1", 1L, 2L);
    }
}
