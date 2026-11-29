package com.stocksim.match.engine;

import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.properties.MatchProperties;
import com.stocksim.match.dto.OrderDealQty;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.entity.TradeOrder;
import com.stocksim.order.event.OrderCreatedEvent;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.order.service.OrderCancelCore;
import com.stocksim.stock.event.StockStatusChangedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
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
    private DealJournal dealJournal;
    @Mock
    private BizNoGenerator bizNoGenerator;
    @Mock
    private OrderCancelCore cancelCore;
    @Mock
    private MatchStats stats;
    @Mock
    private OpenOrderReader openOrderReader;
    @Mock
    private ObjectProvider<MatchTestHooks> testHooks;

    private MatchProperties properties;
    private OrderRegistry registry;
    private DealSeq dealSeq;
    private StripedDispatcher dispatcher;
    private final AtomicInteger dealNos = new AtomicInteger();
    private final AtomicReference<DealJournal.AckSink> ackSink = new AtomicReference<>();
    private final AtomicReference<Consumer<String>> haltHandler = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        properties = new MatchProperties();
        properties.setEngine("striped");
        properties.setStripes(2);
        properties.setQueueCapacity(32);
        registry = new OrderRegistry();
        dealSeq = new DealSeq();
        doAnswer(inv -> {
            ackSink.set(inv.getArgument(0));
            return null;
        }).when(dealJournal).setAckSink(any());
        doAnswer(inv -> {
            haltHandler.set(inv.getArgument(0));
            return null;
        }).when(dealJournal).setHaltHandler(any());
        lenient().when(dealJournal.start()).thenReturn(true);
        lenient().when(dealJournal.offer(any())).thenAnswer(inv -> acceptDraft(inv.getArgument(0)));
        dispatcher = newDispatcher();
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
        ArgumentCaptor<DealDraft> captor = ArgumentCaptor.forClass(DealDraft.class);
        verify(dealJournal).offer(captor.capture());
        assertThat(captor.getValue().context().dealQty()).isEqualTo(100);
        assertThat(captor.getValue().context().dealSeq()).isEqualTo(1);
        assertThat(registry.contains("B1")).isFalse();
        assertThat(registry.contains("S1")).isFalse();
        assertThat(dealSeq.committed()).isEqualTo(1);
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
        ArgumentCaptor<DealDraft> captor = ArgumentCaptor.forClass(DealDraft.class);
        verify(dealJournal).offer(captor.capture());
        assertThat(captor.getValue().context().dealQty()).isEqualTo(70);
        assertThat(captor.getValue().context().dealSeq()).isEqualTo(42);
        assertThat(dealSeq.committed()).isEqualTo(42);
    }

    @Test
    void fullQueueFailsCancelFastWithoutInvokingTransactionCore() throws Exception {
        properties.setQueueCapacity(1);
        dispatcher = newDispatcher();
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
        OrderResponse response = response();

        CompletableFuture<OrderResponse> queued = dispatcher.submitCancel(1L, STOCK, "B1");
        CompletableFuture<OrderResponse> rejected = dispatcher.submitCancel(1L, STOCK, "B1");
        when(cancelCore.cancel(1L, "B1")).thenReturn(response);

        assertThatThrownBy(() -> rejected.get(1, TimeUnit.SECONDS)).hasCauseInstanceOf(RuntimeException.class);
        verify(cancelCore, never()).cancel(1L, "B1");
        release.countDown();
        assertThat(queued.get(2, TimeUnit.SECONDS)).isSameAs(response);
        verify(cancelCore).cancel(1L, "B1");
    }

    @Test
    void failStopBroadcastsAndResumeRebuildsBeforeRestarting() {
        startEmpty();
        dispatcher.dispatch(event(1, "B1", 1L, 1, "10.00", 100));
        assertThat(awaitIdle()).isTrue();
        assertThat(registry.contains("B1")).isTrue();

        haltHandler.get().accept("partial batch");
        awaitRegistryRemoved("B1");

        assertThat(dispatcher.isFailStopped()).isTrue();
        assertThat(dispatcher.isRunning()).isFalse();
        assertThat(registry.contains("B1")).isFalse();
        verify(dealJournal, never()).resumeFromHalt();

        clearInvocations(dealJournal, dealRecordMapper, tradeOrderMapper);
        when(dealRecordMapper.selectMaxDealSeq()).thenReturn(7L);
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of());
        when(dealRecordMapper.selectOpenOrderDealQty()).thenReturn(List.of());

        dispatcher.resume();

        assertThat(dispatcher.isFailStopped()).isFalse();
        assertThat(dispatcher.isRunning()).isTrue();
        InOrder order = inOrder(dealJournal, dealRecordMapper, tradeOrderMapper);
        order.verify(dealJournal).resumeFromHalt();
        order.verify(dealRecordMapper).selectMaxDealSeq();
        order.verify(tradeOrderMapper).selectList(any());
        order.verify(dealRecordMapper).selectOpenOrderDealQty();
        order.verify(dealJournal).start();
    }

    @Test
    void concurrentResumeRebuildsOnlyOnce() throws Exception {
        startEmpty();
        dispatcher.dispatch(event(1, "B1", 1L, 1, "10.00", 100));
        assertThat(awaitIdle()).isTrue();
        haltHandler.get().accept("partial batch");
        awaitRegistryRemoved("B1");

        clearInvocations(dealJournal, dealRecordMapper, tradeOrderMapper);
        CountDownLatch rebuildEntered = new CountDownLatch(1);
        CountDownLatch releaseRebuild = new CountDownLatch(1);
        AtomicInteger rebuilds = new AtomicInteger();
        when(dealRecordMapper.selectMaxDealSeq()).thenAnswer(inv -> {
            rebuilds.incrementAndGet();
            rebuildEntered.countDown();
            assertThat(releaseRebuild.await(2, TimeUnit.SECONDS)).isTrue();
            return 7L;
        });
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of());
        when(dealRecordMapper.selectOpenOrderDealQty()).thenReturn(List.of());

        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(dispatcher::resume);
            assertThat(rebuildEntered.await(1, TimeUnit.SECONDS)).isTrue();
            var second = executor.submit(dispatcher::resume);
            Thread.sleep(100);
            assertThat(rebuilds).hasValue(1);
            assertThat(second.isDone()).isFalse();

            releaseRebuild.countDown();
            first.get(2, TimeUnit.SECONDS);
            second.get(2, TimeUnit.SECONDS);
            verify(dealJournal).resumeFromHalt();
            verify(dealRecordMapper).selectMaxDealSeq();
            verify(dealJournal).start();
            assertThat(dispatcher.isRunning()).isTrue();
            assertThat(dispatcher.isFailStopped()).isFalse();
        } finally {
            releaseRebuild.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void restartRebuildsAfterStoppedPendingFacts() throws Exception {
        CountDownLatch offered = new CountDownLatch(1);
        doAnswer(inv -> {
            offered.countDown();
            return true;
        }).when(dealJournal).offer(any());
        startEmpty();

        dispatcher.dispatch(event(1, "S1", 2L, 2, "9.90", 100));
        dispatcher.dispatch(event(2, "B1", 1L, 1, "10.10", 100));
        assertThat(offered.await(1, TimeUnit.SECONDS)).isTrue();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (((Number) dispatcher.statsSnapshot().get("pendingFactQty")).longValue() == 0
                && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertThat(((Number) dispatcher.statsSnapshot().get("pendingFactQty")).longValue()).isPositive();

        dispatcher.stop();
        clearInvocations(dealJournal, dealRecordMapper, tradeOrderMapper);
        when(dealRecordMapper.selectMaxDealSeq()).thenReturn(1L);
        when(tradeOrderMapper.selectList(any())).thenReturn(List.of());
        when(dealRecordMapper.selectOpenOrderDealQty()).thenReturn(List.of());

        dispatcher.start();

        assertThat(dispatcher.isRunning()).isTrue();
        assertThat(dispatcher.pending()).isZero();
        InOrder order = inOrder(dealJournal, dealRecordMapper, tradeOrderMapper);
        order.verify(dealJournal).stop();
        order.verify(dealRecordMapper).selectMaxDealSeq();
        order.verify(tradeOrderMapper).selectList(any());
        order.verify(dealRecordMapper).selectOpenOrderDealQty();
        order.verify(dealJournal).start();
    }

    @Test
    void journalAckUsesWiredSourceStripeSink() {
        startEmpty();
        assertThat(ackSink.get()).isNotNull();
        assertThat(ackSink.get().submit(new JournalAckCmd(1,
                List.of(new JournalAckCmd.JournalAckLeg("B1", STOCK, 1)), 1, "ack"))).isTrue();
        assertThat(awaitIdle()).isTrue();
    }

    @Test
    void suspensionStatusStopsMatchingAndResumeStatusRetriggersBook() {
        startEmpty();
        dispatcher.dispatch(event(1, "S1", 2L, 2, "9.90", 100));
        assertThat(awaitIdle()).isTrue();
        clearInvocations(dealJournal);

        dispatcher.onStockStatusChanged(new StockStatusChangedEvent(STOCK, 0));
        assertThat(awaitIdle()).isTrue();
        dispatcher.dispatch(event(2, "B1", 1L, 1, "10.10", 100));
        assertThat(awaitIdle()).isTrue();
        verify(dealJournal, never()).offer(any());

        dispatcher.onStockStatusChanged(new StockStatusChangedEvent(STOCK, 1));
        assertThat(awaitIdle()).isTrue();
        verify(dealJournal).offer(any());
    }

    @Test
    void settlementBarrierSuspendsNewMatchingButAllowsExpireAndResume() throws Exception {
        startEmpty();
        dispatcher.dispatch(event(1, "S1", 2L, 2, "9.90", 100));
        assertThat(awaitIdle()).isTrue();
        lenient().when(dealJournal.awaitIdle(3_000)).thenReturn(true);
        clearInvocations(dealJournal);

        dispatcher.drainAndHalt();
        assertThat(dispatcher.isRunning()).isTrue();
        assertThat(dispatcher.isSuspended()).isTrue();
        dispatcher.dispatch(event(2, "B1", 1L, 1, "10.10", 100));
        assertThat(awaitIdle()).isTrue();
        verify(dealJournal, never()).offer(any());

        when(cancelCore.expire("S1")).thenReturn(true);
        assertThat(dispatcher.submitExpire(STOCK, "S1").get(1, TimeUnit.SECONDS)).isTrue();

        dispatcher.resume();
        assertThat(dispatcher.isSuspended()).isFalse();
        dispatcher.dispatch(event(3, "S2", 2L, 2, "9.90", 100));
        dispatcher.dispatch(event(4, "B2", 1L, 1, "10.10", 100));
        assertThat(awaitIdle()).isTrue();
        verify(dealJournal).offer(any());
    }

    @Test
    void settlementBarrierWaitsForJournalIdle() throws Exception {
        startEmpty();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(dealJournal.awaitIdle(3_000)).thenAnswer(inv -> {
            entered.countDown();
            return release.await(2, TimeUnit.SECONDS);
        });
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var future = executor.submit(dispatcher::drainAndHalt);
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(dispatcher.isSuspended()).isTrue();
            assertThat(future.isDone()).isFalse();
            release.countDown();
            future.get(1, TimeUnit.SECONDS);
            assertThat(dispatcher.isSuspended()).isTrue();
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void gracefulStopProcessesFinalJournalAckBeforeStoppingWorkers() throws Exception {
        CountDownLatch offered = new CountDownLatch(1);
        AtomicReference<DealDraft> draft = new AtomicReference<>();
        doAnswer(inv -> {
            draft.set(inv.getArgument(0));
            offered.countDown();
            return true;
        }).when(dealJournal).offer(any());
        doAnswer(inv -> {
            acceptDraft(draft.get());
            return null;
        }).when(dealJournal).stop();
        startEmpty();

        dispatcher.dispatch(event(1, "B1", 1L, 1, "10.00", 100));
        dispatcher.dispatch(event(2, "S1", 2L, 2, "10.00", 100));
        assertThat(offered.await(1, TimeUnit.SECONDS)).isTrue();

        dispatcher.stop();

        assertThat(dispatcher.pending()).isZero();
        assertThat(dealSeq.committed()).isEqualTo(1);
        verify(dealJournal).stop();
    }

    @Test
    void statsSnapshotContainsQueueAndCommitWatermark() {
        startEmpty();
        dispatcher.dispatch(event(1, "B1", 1L, 1, "10.00", 100));
        assertThat(awaitIdle()).isTrue();
        dealSeq.next();

        var snapshot = dispatcher.statsSnapshot();
        assertThat(snapshot).containsEntry("running", true)
                .containsEntry("suspended", false)
                .containsEntry("failStopped", false)
                .containsEntry("dealSeqCurrent", 1L)
                .containsEntry("dealSeqCommitted", 0L)
                .containsEntry("dealSeqLag", 1L);
        assertThat((List<?>) snapshot.get("stripes")).hasSize(2);
    }

    private StripedDispatcher newDispatcher() {
        return new StripedDispatcher(properties, registry, tradeOrderMapper, dealRecordMapper,
                stockStatusReader, dealJournal, bizNoGenerator, dealSeq, cancelCore, stats, openOrderReader, testHooks);
    }

    private boolean acceptDraft(DealDraft draft) {
        DealContext context = draft.context();
        return ackSink.get().submit(new JournalAckCmd(draft.sourceStripe(), List.of(
                new JournalAckCmd.JournalAckLeg(context.buyerOrderNo(), context.stockCode(), context.dealQty()),
                new JournalAckCmd.JournalAckLeg(context.sellerOrderNo(), context.stockCode(), context.dealQty())),
                context.dealSeq(), draft.traceId()));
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

    private void awaitRegistryRemoved(String orderNo) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (registry.contains(orderNo) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertThat(registry.contains(orderNo)).isFalse();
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

    private OrderResponse response() {
        return new OrderResponse("B1", STOCK, 1, 1, new BigDecimal("10.00"), 100L,
                0L, BigDecimal.ZERO, BigDecimal.ZERO, 0L, BigDecimal.ZERO, 4,
                LocalDate.of(2026, 11, 13), null, null, T0);
    }
}
