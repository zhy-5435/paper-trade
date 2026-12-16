package com.stocksim.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.match.engine.MatchDispatcher;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.util.OrderStateMachine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderCancelServiceTest {

    private static final LocalDate D = LocalDate.of(2026, 11, 13);

    @Mock
    private TradeOrderMapper tradeOrderMapper;
    @Mock
    private MatchDispatcher dispatcher;

    private OrderCancelService service;

    @BeforeEach
    void setUp() {
        service = new OrderCancelService(tradeOrderMapper, dispatcher);
    }

    private OrderResponse response(int status) {
        return new OrderResponse("O1", "600000", 1, 1, new BigDecimal("10.00"), 100L, 0L,
                BigDecimal.ZERO, BigDecimal.ZERO, 0L, BigDecimal.ZERO, status, D,
                D.atTime(15, 0), null, LocalDateTime.now());
    }

    private TradeOrder order(int status, long userId) {
        TradeOrder o = new TradeOrder();
        o.setId(1L);
        o.setOrderNo("O1");
        o.setUserId(userId);
        o.setStockCode("600000");
        o.setDirection(1);
        o.setEntrustPrice(new BigDecimal("10.00"));
        o.setEntrustQty(100L);
        o.setMatchedQty(0L);
        o.setStatus(status);
        o.setTradeDate(D);
        return o;
    }

    @Test
    void cancelDelegatesToDispatcherAndReturnsAcceptedResponse() {
        when(tradeOrderMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(order(OrderStateMachine.PENDING, 2L));
        when(dispatcher.submitCancel(2L, "600000", "O1"))
                .thenReturn(CompletableFuture.completedFuture(response(OrderStateMachine.CANCELED)));

        OrderResponse result = service.cancelByUser(2L, "O1");

        assertThat(result.status()).isEqualTo(OrderStateMachine.CANCELED);
        verify(dispatcher).submitCancel(2L, "600000", "O1");
    }

    @Test
    void cancelMissingOrder1001() {
        when(tradeOrderMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(null);

        assertThatThrownBy(() -> service.cancelByUser(2L, "O404"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(1001);
    }

    @Test
    void cancelOtherUsersOrder1003() {
        when(tradeOrderMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(order(OrderStateMachine.PENDING, 3L));

        assertThatThrownBy(() -> service.cancelByUser(2L, "O1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(1003);
    }

    @Test
    void cancelTerminalOrder3007() {
        when(tradeOrderMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(order(OrderStateMachine.FILLED, 2L));

        assertThatThrownBy(() -> service.cancelByUser(2L, "O1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(3007);
    }

    @Test
    void cancelFailureFromCommandPropagatesBizException() {
        when(tradeOrderMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(order(OrderStateMachine.PENDING, 2L));
        CompletableFuture<OrderResponse> failed = new CompletableFuture<>();
        failed.completeExceptionally(new BizException(ErrorCode.MATCH_CONFLICT, "订单已终态"));
        when(dispatcher.submitCancel(2L, "600000", "O1")).thenReturn(failed);

        assertThatThrownBy(() -> service.cancelByUser(2L, "O1"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode().getCode())
                .isEqualTo(4002);
    }

    @Test
    void expireOneReturnsDispatcherResult() {
        when(dispatcher.submitExpire("600000", "O1")).thenReturn(CompletableFuture.completedFuture(true));

        assertThat(service.expireOne("O1", "600000")).isTrue();
        ArgumentCaptor<String> stock = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> orderNo = ArgumentCaptor.forClass(String.class);
        verify(dispatcher).submitExpire(stock.capture(), orderNo.capture());
        assertThat(stock.getValue()).isEqualTo("600000");
        assertThat(orderNo.getValue()).isEqualTo("O1");
    }

    @Test
    void expireOneSwallowsCommandFailure() {
        when(dispatcher.submitExpire("600000", "O1"))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("match stopped")));

        assertThat(service.expireOne("O1", "600000")).isFalse();
    }
}
