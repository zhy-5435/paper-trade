package com.stocksim.order.coalesce;

import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.properties.AcceptGroupCommitProperties;
import com.stocksim.order.dto.CoalescedOrderRequest;
import com.stocksim.order.dto.CoalescedOrderResult;
import com.stocksim.order.dto.CreateOrderRequest;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.service.OrderService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** H2 协调器语义：攒批触发、逐单失败隔离、系统异常降级、队列满背压、业务异常不降级。 */
class OrderAcceptCoalescerTest {

    private AcceptGroupCommitProperties properties;
    private OrderService orderService;
    private OrderAcceptCoalescer coalescer;

    @BeforeEach
    void setUp() {
        properties = new AcceptGroupCommitProperties();
        properties.setEnabled(true);
        properties.setMaxSize(4);
        properties.setMaxWaitMs(20);
        properties.setQueueCapacity(64);
        orderService = mock(OrderService.class);
        coalescer = new OrderAcceptCoalescer(properties, orderService, new SimpleMeterRegistry());
    }

    @AfterEach
    void tearDown() {
        coalescer.shutdown();
    }

    private static CreateOrderRequest request(String requestId) {
        return new CreateOrderRequest(requestId, "600000", 1, new BigDecimal("11.00"), 100L);
    }

    private static List<CoalescedOrderResult> acceptAll(List<CoalescedOrderRequest> requests) {
        return requests.stream()
                .map(r -> CoalescedOrderResult.accepted(r.request().requestId(), mock(OrderResponse.class)))
                .toList();
    }

    @Test
    void coalescesUpToMaxSizeAndCompletesInOrder() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch invoked = new CountDownLatch(1);
        doAnswer(invocation -> {
            invoked.countDown();
            release.await(3, TimeUnit.SECONDS);
            return acceptAll(invocation.getArgument(0));
        }).when(orderService).createCoalesced(anyList());

        List<CompletableFuture<OrderResponse>> futures = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            futures.add(coalescer.submit((long) i, request("R" + i)));
        }
        assertThat(invoked.await(2, TimeUnit.SECONDS)).isTrue();
        release.countDown();
        for (var future : futures) {
            assertThat(future.get(2, TimeUnit.SECONDS)).isNotNull();
        }

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<CoalescedOrderRequest>> captor = ArgumentCaptor.forClass(List.class);
        verify(orderService).createCoalesced(captor.capture());
        assertThat(captor.getValue()).hasSize(4);
        assertThat(captor.getValue()).extracting(r -> r.request().requestId())
                .containsExactly("R1", "R2", "R3", "R4");
        verify(orderService, never()).createOrder(any(), any());
    }

    @Test
    void lingerExpiresFlushesPartialBatch() throws Exception {
        when(orderService.createCoalesced(anyList())).thenAnswer(inv -> acceptAll(inv.getArgument(0)));
        CompletableFuture<OrderResponse> future = coalescer.submit(1L, request("R1"));
        assertThat(future.get(2, TimeUnit.SECONDS)).isNotNull();
        verify(orderService).createCoalesced(anyList());
    }

    @Test
    void businessFailureIsolatedPerOrder() throws Exception {
        when(orderService.createCoalesced(anyList())).thenAnswer(inv -> {
            List<CoalescedOrderRequest> requests = inv.getArgument(0);
            List<CoalescedOrderResult> results = new ArrayList<>();
            for (CoalescedOrderRequest r : requests) {
                if (r.request().requestId().equals("R2")) {
                    results.add(CoalescedOrderResult.rejected("R2",
                            new BizException(ErrorCode.BALANCE_NOT_ENOUGH, "余额不足")));
                } else {
                    results.add(CoalescedOrderResult.accepted(r.request().requestId(), mock(OrderResponse.class)));
                }
            }
            return results;
        });

        CompletableFuture<OrderResponse> ok = coalescer.submit(1L, request("R1"));
        CompletableFuture<OrderResponse> bad = coalescer.submit(2L, request("R2"));
        assertThat(ok.get(2, TimeUnit.SECONDS)).isNotNull();
        assertThat(bad).failsWithin(2, TimeUnit.SECONDS)
                .withThrowableOfType(java.util.concurrent.ExecutionException.class)
                .havingCause().isInstanceOf(BizException.class);
        verify(orderService, never()).createOrder(any(), any());
    }

    @Test
    void systemExceptionFallsBackToSynchronousPerOrder() throws Exception {
        when(orderService.createCoalesced(anyList())).thenThrow(new IllegalStateException("deadlock"));
        when(orderService.createOrder(any(), any())).thenReturn(mock(OrderResponse.class));

        CompletableFuture<OrderResponse> f1 = coalescer.submit(1L, request("R1"));
        CompletableFuture<OrderResponse> f2 = coalescer.submit(2L, request("R2"));
        assertThat(f1.get(3, TimeUnit.SECONDS)).isNotNull();
        assertThat(f2.get(3, TimeUnit.SECONDS)).isNotNull();
        verify(orderService, after(1000).times(2)).createOrder(any(), any());
    }

    @Test
    void lockFailureBizExceptionDoesNotFallback() throws Exception {
        when(orderService.createCoalesced(anyList()))
                .thenThrow(new BizException(ErrorCode.SYSTEM_BUSY, "账户繁忙，请重试"));
        CompletableFuture<OrderResponse> future = coalescer.submit(1L, request("R1"));
        assertThat(future).failsWithin(2, TimeUnit.SECONDS)
                .withThrowableOfType(java.util.concurrent.ExecutionException.class)
                .havingCause().isInstanceOf(BizException.class);
        verify(orderService, after(500).never()).createOrder(any(), any());
    }

    @Test
    void queueFullReturnsNullForSynchronousBackpressure() throws Exception {
        properties.setQueueCapacity(1);
        coalescer.shutdown();
        coalescer = new OrderAcceptCoalescer(properties, orderService, new SimpleMeterRegistry());
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch invoked = new CountDownLatch(1);
        doAnswer(invocation -> {
            invoked.countDown();
            release.await(3, TimeUnit.SECONDS);
            return acceptAll(invocation.getArgument(0));
        }).when(orderService).createCoalesced(anyList());

        assertThat(coalescer.submit(1L, request("R1"))).isNotNull();
        assertThat(invoked.await(2, TimeUnit.SECONDS)).isTrue();
        // 协调线程正处理 R1，队列容量 1：R2 占满队列后 R3 必须返回 null 走同步背压
        assertThat(coalescer.submit(2L, request("R2"))).isNotNull();
        assertThat(coalescer.submit(3L, request("R3"))).isNull();
        release.countDown();
        verify(orderService, after(1000).atLeast(2)).createCoalesced(anyList());
    }

    @Test
    void disabledDoesNotStartWorkerButStillAllowsExplicitSubmit() {
        coalescer.shutdown();
        properties.setEnabled(false);
        OrderAcceptCoalescer disabled = new OrderAcceptCoalescer(properties, orderService, new SimpleMeterRegistry());
        try {
            assertThat(disabled.isEnabled()).isFalse();
            // 关闭时控制器不会调用 submit；此处仅验证不会有后台线程消费（future 永不完成）
            CompletableFuture<OrderResponse> future = disabled.submit(1L, request("R1"));
            assertThat(future).isNotDone();
            verify(orderService, after(300).never()).createCoalesced(anyList());
        } finally {
            disabled.shutdown();
        }
    }
}