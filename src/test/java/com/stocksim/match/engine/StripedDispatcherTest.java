package com.stocksim.match.engine;

import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.properties.MatchProperties;
import com.stocksim.match.dto.OrderDealQty;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.match.notify.DealNotify;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.event.OrderCreatedEvent;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.service.OrderCancelCore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StripedDispatcherTest {

    private static final String STOCK = "600000";
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 11, 13, 9, 30);

    @Mock
    private TradeOrderMapper tradeOrderMapper;
    @Mock
    private DealRecordMapper dealRecordMapper;
    @Mock
    private StockStatusReader stockStatusReader;
    @Mock
    private DealNotify dealNotify;
    @Mock
    private BizNoGenerator bizNoGenerator;
    @Mock
    private OrderCancelCore cancelCore;
    @Mock
    private MatchStats stats;
    @Mock
    private OpenOrderReader openOrderReader;

    private MatchProperties properties;
    private OrderRegistry registry;
    private DealSeq dealSeq;
    private StripedDispatcher dispatcher;
    private final AtomicInteger dealNos = new AtomicInteger();

    @BeforeEach
    void setUp() {
        properties = new MatchProperties();
        properties.setEngine("striped");
        properties.setStripes(2);
        properties.setQueueCapacity(32);
        registry = new OrderRegistry();
        dealSeq = new DealSeq();
        dispatcher = new StripedDispatcher(properties, registry, tradeOrderMapper, dealRecordMapper,
                stockStatusReader, dealNotify, bizNoGenerator, dealSeq, cancelCore, stats, openOrderReader);
        lenient().when(stockStatusReader.isTradable(STOCK)).thenReturn(true);
        lenient().when(bizNoGenerator.dealNo()).thenAnswer(inv -> "D" + dealNos.incrementAndGet());
    }

    @AfterEach
    void tearDown() {
        dispatcher.stop();
    }

    @Test
    void sameStockCommandsAreSerializedAndMatchWithoutRedisLock() {
        startEmpty();

        dispatcher.dispatch(event(1, "B1", 1L, 1, "10.00", 100));
        dispatcher.dispatch(event(2, "S1", 2L, 2, "10.00", 100));

        assertThat(awaitIdle()).isTrue();
        ArgumentCaptor<DealContext> captor = ArgumentCaptor.forClass(DealContext.class);
        verify(dealNotify).onDeal(captor.capture());
        assertThat(captor.getValue().dealQty()).isEqualTo(100);
        assertThat(captor.getValue().dealSeq()).isEqualTo(1);
        assertThat(registry.contains("B1")).isFalse();
        assertThat(registry.contains("S1")).isFalse();
    }

    @Test
    void rebuildRestoresDbRemainAndReadyTickResumesMatching() {
        when(dealRecordMapper.selectMaxDealSeq()).thenReturn(41L);
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of(
                tradeOrder(1, "B1", 1L, 1, "10.00", 100),
                tradeOrder(2, "S1", 2L, 2, "10.00", 70)));
        when(dealRecordMapper.selectOpenOrderDealQty()).thenReturn(List.of(dealQty("B1", 30)));
        dispatcher.rebuild();

        assertThat(dealSeq.current()).isEqualTo(41);
        assertThat(registry.contains("B1")).isTrue();
        assertThat(registry.contains("S1")).isTrue();
        dispatcher.start();
        dispatcher.onApplicationEvent(null);

        assertThat(awaitIdle()).isTrue();
        ArgumentCaptor<DealContext> captor = ArgumentCaptor.forClass(DealContext.class);
        verify(dealNotify).onDeal(captor.capture());
        assertThat(captor.getValue().dealQty()).isEqualTo(70);
        assertThat(captor.getValue().dealSeq()).isEqualTo(42);
        assertThat(dealSeq.committed()).isEqualTo(42);
    }

    @Test
    void fullQueueFailsCancelFastWithoutInvokingTransactionCore() throws Exception {
        properties.setQueueCapacity(1);
        dispatcher = new StripedDispatcher(properties, registry, tradeOrderMapper, dealRecordMapper,
                stockStatusReader, dealNotify, bizNoGenerator, dealSeq, cancelCore, stats, openOrderReader);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            started.countDown();
            assertThat(release.await(2, TimeUnit.SECONDS)).isTrue();
            return true;
        }).when(stockStatusReader).isTradable(STOCK);
        startEmpty();
        dispatcher.tick(STOCK);
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        OrderResponse response = new OrderResponse("B1", STOCK, 1, 1, new BigDecimal("10.00"), 100L,
                0L, BigDecimal.ZERO, BigDecimal.ZERO, 0L, BigDecimal.ZERO, 4,
                LocalDate.of(2026, 11, 13), null, null, T0);
        when(cancelCore.cancel(1L, "B1")).thenReturn(response);

        CompletableFuture<OrderResponse> queued = dispatcher.submitCancel(1L, STOCK, "B1");
        CompletableFuture<OrderResponse> rejected = dispatcher.submitCancel(1L, STOCK, "B1");

        assertThatThrownBy(() -> rejected.get(1, TimeUnit.SECONDS)).hasCauseInstanceOf(RuntimeException.class);
        verify(cancelCore, never()).cancel(1L, "B1");
        release.countDown();
        assertThat(queued.get(2, TimeUnit.SECONDS)).isSameAs(response);
        verify(cancelCore).cancel(1L, "B1");
    }

    private void startEmpty() {
        when(dealRecordMapper.selectMaxDealSeq()).thenReturn(null);
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of());
        when(dealRecordMapper.selectOpenOrderDealQty()).thenReturn(List.of());
        dispatcher.rebuild();
        dispatcher.start();
    }

    private boolean awaitIdle() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (dispatcher.pending() != 0 && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return dispatcher.pending() == 0;
    }

    private OrderCreatedEvent event(long id, String orderNo, Long userId, int direction,
                                    String price, long qty) {
        return new OrderCreatedEvent(new OrderSnapshot(id, orderNo, userId, STOCK, direction,
                new BigDecimal(price), qty, T0));
    }

    private TradeOrder tradeOrder(long id, String orderNo, Long userId, int direction,
                                  String price, long qty) {
        TradeOrder order = new TradeOrder();
        order.setId(id);
        order.setOrderNo(orderNo);
        order.setUserId(userId);
        order.setStockCode(STOCK);
        order.setDirection(direction);
        order.setEntrustPrice(new BigDecimal(price));
        order.setEntrustQty(qty);
        order.setCreateTime(T0);
        return order;
    }

    private OrderDealQty dealQty(String orderNo, long qty) {
        OrderDealQty row = new OrderDealQty();
        row.setOrderNo(orderNo);
        row.setDealQty(qty);
        return row;
    }
}
