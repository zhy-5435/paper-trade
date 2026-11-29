package com.stocksim.match.engine;

import com.stocksim.common.BizException;
import com.stocksim.common.BizNoGenerator;
import com.stocksim.common.ErrorCode;
import com.stocksim.match.book.BookOrder;
import com.stocksim.order.dto.OrderResponse;
import com.stocksim.order.service.OrderCancelCore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;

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
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StockMatchWorkerTest {

    private static final String STOCK = "600000";
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 11, 13, 9, 30);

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

    private OrderRegistry registry;
    private DealSeq dealSeq;
    private StockMatchWorker worker;
    private final AtomicInteger dealNos = new AtomicInteger();

    @BeforeEach
    void setUp() {
        registry = new OrderRegistry();
        dealSeq = new DealSeq();
        worker = new StockMatchWorker(0, 32, registry, stockStatusReader, dealJournal, bizNoGenerator,
                dealSeq, cancelCore, stats, openOrderReader, null);
        lenient().when(stockStatusReader.isTradable(STOCK)).thenReturn(true);
        lenient().when(bizNoGenerator.dealNo()).thenAnswer(inv -> "D" + dealNos.incrementAndGet());
        lenient().when(dealJournal.offer(any())).thenAnswer(inv -> acceptDraft(inv.getArgument(0)));
    }

    @AfterEach
    void tearDown() throws Exception {
        worker.requestFailStop();
        if (worker.thread() != null) {
            worker.thread().join(2_000);
        }
    }

    @Test
    void offersDraftBeforeReducingBookAndRemovesRegistryEntriesAfterAck() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            entered.countDown();
            assertThat(release.await(2, TimeUnit.SECONDS)).isTrue();
            return acceptDraft(inv.getArgument(0));
        }).when(dealJournal).offer(any());
        worker.start();

        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        assertThat(worker.awaitIdle(2_000)).isTrue();
        submit(snapshot(2, "S1", 2L, 2, "10.00", 100));

        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(worker.book(STOCK).bestBid().getRemainQty()).isEqualTo(100);
        assertThat(worker.book(STOCK).bestAsk().getRemainQty()).isEqualTo(100);

        release.countDown();
        assertThat(worker.awaitIdle(2_000)).isTrue();
        assertThat(worker.book(STOCK).contains("B1")).isFalse();
        assertThat(worker.book(STOCK).contains("S1")).isFalse();
        assertThat(registry.contains("B1")).isFalse();
        assertThat(registry.contains("S1")).isFalse();
        assertThat(dealSeq.committed()).isEqualTo(1);

        ArgumentCaptor<DealDraft> captor = ArgumentCaptor.forClass(DealDraft.class);
        verify(dealJournal).offer(captor.capture());
        DealContext context = captor.getValue().context();
        assertThat(context.dealPrice()).isEqualByComparingTo("10.00");
        assertThat(context.dealQty()).isEqualTo(100);
        assertThat(context.buyerOrderNo()).isEqualTo("B1");
        assertThat(context.sellerOrderNo()).isEqualTo("S1");
    }

    @Test
    void journalBackpressureLeavesBookUnchangedForRetry() {
        doReturn(false).when(dealJournal).offer(any());
        worker.start();

        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        submit(snapshot(2, "S1", 2L, 2, "10.00", 100));

        assertThat(worker.awaitIdle(2_000)).isTrue();
        assertThat(worker.book(STOCK).bestBid().getRemainQty()).isEqualTo(100);
        assertThat(worker.book(STOCK).bestAsk().getRemainQty()).isEqualTo(100);
        assertThat(registry.contains("B1")).isTrue();
        assertThat(registry.contains("S1")).isTrue();
        assertThat(dealSeq.committed()).isZero();
        verify(dealJournal).offer(any());
    }

    @Test
    void pendingCancelReturnsConflictBeforeDbUnfreeze() throws Exception {
        CountDownLatch offered = new CountDownLatch(1);
        doAnswer(inv -> {
            offered.countDown();
            return true;
        }).when(dealJournal).offer(any());
        worker.start();
        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        submit(snapshot(2, "S1", 2L, 2, "10.00", 100));
        assertThat(offered.await(2, TimeUnit.SECONDS)).isTrue();
        awaitPending("B1", 100);

        CompletableFuture<OrderResponse> future = new CompletableFuture<>();
        assertThat(worker.submit(new MatchCommand.CancelCmd("B1", STOCK, 1L, "cancel", future))).isTrue();

        assertThatThrownBy(() -> future.get(2, TimeUnit.SECONDS))
                .hasCauseInstanceOf(BizException.class)
                .cause().hasFieldOrPropertyWithValue("errorCode", ErrorCode.MATCH_CONFLICT);
        verify(cancelCore, never()).cancel(1L, "B1");
        assertThat(registry.contains("B1")).isTrue();
    }

    @Test
    void registryRemovalWaitsForJournalAck() throws Exception {
        CountDownLatch offered = new CountDownLatch(1);
        doAnswer(inv -> {
            offered.countDown();
            return true;
        }).when(dealJournal).offer(any());
        worker.start();
        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        submit(snapshot(2, "S1", 2L, 2, "10.00", 100));
        assertThat(offered.await(2, TimeUnit.SECONDS)).isTrue();
        awaitPending("B1", 100);

        assertThat(worker.book(STOCK).contains("B1")).isFalse();
        assertThat(registry.contains("B1")).isTrue();
        ArgumentCaptor<DealDraft> captor = ArgumentCaptor.forClass(DealDraft.class);
        verify(dealJournal).offer(captor.capture());
        DealDraft draft = captor.getValue();
        assertThat(worker.submit(ack(draft))).isTrue();

        assertThat(worker.awaitIdle(2_000)).isTrue();
        assertThat(registry.contains("B1")).isFalse();
        assertThat(registry.contains("S1")).isFalse();
    }

    @Test
    void duplicateOrderAndSweepAreIgnoredWhileFactPending() throws Exception {
        CountDownLatch offered = new CountDownLatch(1);
        doAnswer(inv -> {
            offered.countDown();
            return true;
        }).when(dealJournal).offer(any());
        worker.start();
        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        submit(snapshot(2, "S1", 2L, 2, "10.00", 100));
        assertThat(offered.await(2, TimeUnit.SECONDS)).isTrue();
        awaitPending("B1", 100);

        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        assertThat(worker.submit(new MatchCommand.SweepOrderCmd(STOCK, "B1", "duplicate"))).isTrue();
        awaitOutstanding();

        verifyNoInteractions(openOrderReader);
        verify(dealJournal).offer(any());
    }

    @Test
    void partialFillAckKeepsRegistryUntilRemainingQuantityIsGone() {
        worker.start();
        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        submit(snapshot(2, "S1", 2L, 2, "10.00", 30));

        assertThat(worker.awaitIdle(2_000)).isTrue();
        assertThat(worker.book(STOCK).bestBid().getRemainQty()).isEqualTo(70);
        assertThat(registry.contains("B1")).isTrue();
        assertThat(registry.contains("S1")).isFalse();
    }

    @Test
    void cancelRunsOnOwnerAndRemovesOnlyAfterSuccess() throws Exception {
        worker.restore(bookOrder(1, "B1", 1L, 1, "10.00", 100));
        OrderResponse response = response();
        when(cancelCore.cancel(1L, "B1")).thenReturn(response);
        worker.start();
        CompletableFuture<OrderResponse> future = new CompletableFuture<>();

        assertThat(worker.submit(new MatchCommand.CancelCmd("B1", STOCK, 1L, "cancel", future))).isTrue();

        assertThat(future.get(2, TimeUnit.SECONDS)).isSameAs(response);
        assertThat(worker.book(STOCK).contains("B1")).isFalse();
        assertThat(registry.contains("B1")).isFalse();
    }

    @Test
    void failedCancelKeepsOrderInBook() throws Exception {
        worker.restore(bookOrder(1, "B1", 1L, 1, "10.00", 100));
        when(cancelCore.cancel(1L, "B1")).thenThrow(new BizException(ErrorCode.MATCH_CONFLICT, "在途记账"));
        worker.start();
        CompletableFuture<OrderResponse> future = new CompletableFuture<>();

        worker.submit(new MatchCommand.CancelCmd("B1", STOCK, 1L, "cancel", future));

        assertThatThrownBy(() -> future.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(BizException.class);
        assertThat(worker.book(STOCK).contains("B1")).isTrue();
        assertThat(registry.contains("B1")).isTrue();
    }

    @Test
    void expireUsesSameOwnerThreadAndRemovesOnSuccess() throws Exception {
        worker.restore(bookOrder(1, "B1", 1L, 1, "10.00", 100));
        when(cancelCore.expire("B1")).thenReturn(true);
        worker.start();
        CompletableFuture<Boolean> future = new CompletableFuture<>();

        worker.submit(new MatchCommand.ExpireCmd("B1", STOCK, "expire", future));

        assertThat(future.get(2, TimeUnit.SECONDS)).isTrue();
        assertThat(worker.book(STOCK).contains("B1")).isFalse();
        assertThat(registry.contains("B1")).isFalse();
    }

    @Test
    void expireReturnsFalseWhileFactPending() throws Exception {
        CountDownLatch offered = new CountDownLatch(1);
        doAnswer(inv -> {
            offered.countDown();
            return true;
        }).when(dealJournal).offer(any());
        worker.start();
        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        submit(snapshot(2, "S1", 2L, 2, "10.00", 100));
        assertThat(offered.await(2, TimeUnit.SECONDS)).isTrue();
        awaitPending("B1", 100);
        CompletableFuture<Boolean> future = new CompletableFuture<>();

        worker.submit(new MatchCommand.ExpireCmd("B1", STOCK, "expire", future));

        assertThat(future.get(2, TimeUnit.SECONDS)).isFalse();
        verify(cancelCore, never()).expire("B1");
    }

    @Test
    void suspendedStockPreservesCrossingOrders() {
        when(stockStatusReader.isTradable(STOCK)).thenReturn(false);
        worker.start();

        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        submit(snapshot(2, "S1", 2L, 2, "10.00", 100));

        assertThat(worker.awaitIdle(2_000)).isTrue();
        verifyNoInteractions(dealJournal);
        assertThat(worker.book(STOCK).contains("B1")).isTrue();
        assertThat(worker.book(STOCK).contains("S1")).isTrue();
    }

    @Test
    void selfTradeBreaksWithoutSkippingRestingOrder() {
        worker.start();

        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        submit(snapshot(2, "S1", 1L, 2, "10.00", 100));

        assertThat(worker.awaitIdle(2_000)).isTrue();
        verifyNoInteractions(dealJournal);
        assertThat(worker.book(STOCK).bestBid().getOrderNo()).isEqualTo("B1");
        assertThat(worker.book(STOCK).bestAsk().getOrderNo()).isEqualTo("S1");
    }

    @Test
    void differentStocksInSameStripeDoNotCrossMatch() {
        worker.start();

        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        assertThat(worker.submit(new MatchCommand.NewOrderCmd(new OrderSnapshot(2, "S1", 2L, "000001",
                2, new BigDecimal("10.00"), 100, T0), "trace-1"))).isTrue();

        assertThat(worker.awaitIdle(2_000)).isTrue();
        verifyNoInteractions(dealJournal);
        assertThat(worker.book(STOCK).contains("B1")).isTrue();
        assertThat(worker.book("000001").contains("S1")).isTrue();
    }

    @Test
    void traceIdIsPropagatedToDealDraft() {
        doAnswer(inv -> {
            DealDraft draft = inv.getArgument(0);
            assertThat(MDC.get("traceId")).isEqualTo("trace-1");
            assertThat(draft.traceId()).isEqualTo("trace-1");
            return acceptDraft(draft);
        }).when(dealJournal).offer(any());
        worker.start();

        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        submit(snapshot(2, "S1", 2L, 2, "10.00", 100));

        assertThat(worker.awaitIdle(2_000)).isTrue();
        verify(dealJournal).offer(any());
    }

    @Test
    void sweepReloadsOpenOrderFromDbInsteadOfTrustingSnapshot() {
        worker.start();
        submit(snapshot(1, "S1", 2L, 2, "10.00", 100));
        assertThat(worker.awaitIdle(2_000)).isTrue();
        when(openOrderReader.load("B1")).thenReturn(bookOrder(2, "B1", 1L, 1, "10.00", 100));

        assertThat(worker.submit(new MatchCommand.SweepOrderCmd(STOCK, "B1", "sweep"))).isTrue();
        assertThat(worker.awaitIdle(2_000)).isTrue();

        verify(dealJournal).offer(any());
        assertThat(worker.book(STOCK).contains("B1")).isFalse();
        assertThat(worker.book(STOCK).contains("S1")).isFalse();
    }

    @Test
    void sweepSkipsOrderAlreadyFullyTradedInDb() {
        when(openOrderReader.load("B1")).thenReturn(null);
        worker.start();

        assertThat(worker.submit(new MatchCommand.SweepOrderCmd(STOCK, "B1", "sweep"))).isTrue();
        assertThat(worker.awaitIdle(2_000)).isTrue();

        verifyNoInteractions(dealJournal);
        assertThat(worker.book(STOCK).contains("B1")).isFalse();
    }

    @Test
    void boundedQueueRejectsWithoutBlockingProducer() {
        StockMatchWorker notStarted = new StockMatchWorker(1, 1, registry, stockStatusReader, dealJournal,
                bizNoGenerator, dealSeq, cancelCore, stats, openOrderReader, null);
        MatchCommand first = new MatchCommand.TickCmd(STOCK, "1");
        MatchCommand second = new MatchCommand.TickCmd(STOCK, "2");

        assertThat(notStarted.submit(first)).isTrue();
        assertThat(notStarted.submit(second)).isFalse();
    }

    @Test
    void haltInterruptsWorkerPauseAndDiscardsOutstandingCommand() throws Exception {
        MatchTestHooks hooks = new MatchTestHooks();
        worker = new StockMatchWorker(0, 32, registry, stockStatusReader, dealJournal, bizNoGenerator,
                dealSeq, cancelCore, stats, openOrderReader, hooks);
        hooks.pauseWorker();
        worker.start();
        assertThat(worker.submit(new MatchCommand.TickCmd(STOCK, "paused"))).isTrue();
        assertThat(hooks.awaitWorkerPaused(1_000)).isTrue();

        worker.requestHalt();
        worker.thread().join(1_000);

        assertThat(worker.isAlive()).isFalse();
        assertThat(worker.outstanding()).isZero();
        hooks.resumeWorker();
    }

    @Test
    void haltClosesSubmissionAndLeavesNoQueuedWorkForNextGeneration() throws Exception {
        worker.start();

        worker.requestHalt();
        worker.thread().join(2_000);

        assertThat(worker.isAlive()).isFalse();
        assertThat(worker.submit(new MatchCommand.TickCmd(STOCK, "late"))).isFalse();
        assertThat(worker.queueSize()).isZero();
        assertThat(worker.outstanding()).isZero();

        worker.start();
        assertThat(worker.awaitIdle(2_000)).isTrue();
        assertThat(worker.queueSize()).isZero();
    }

    @Test
    void clearRejectsLiveWorkerToPreventCrossGenerationStateReset() {
        worker.start();

        assertThatThrownBy(worker::clear)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("尚未退出");
    }

    @Test
    void failStopClearsBooksPendingFactsAndRegistry() throws Exception {
        CountDownLatch offered = new CountDownLatch(1);
        doAnswer(inv -> {
            offered.countDown();
            return true;
        }).when(dealJournal).offer(any());
        worker.start();
        submit(snapshot(1, "B1", 1L, 1, "10.00", 100));
        submit(snapshot(2, "S1", 2L, 2, "10.00", 100));
        assertThat(offered.await(2, TimeUnit.SECONDS)).isTrue();
        awaitPending("B1", 100);

        worker.requestFailStop();
        worker.thread().join(2_000);

        assertThat(worker.isAlive()).isFalse();
        assertThat(worker.book(STOCK).contains("B1")).isFalse();
        assertThat(worker.pendingFactTotal()).isZero();
        assertThat(registry.contains("B1")).isFalse();
        assertThat(worker.submit(new MatchCommand.TickCmd(STOCK, "after-halt"))).isFalse();
    }

    private void awaitPending(String orderNo, long qty) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (worker.pendingFactQty(orderNo) != qty && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertThat(worker.pendingFactQty(orderNo)).isEqualTo(qty);
    }

    private void awaitOutstanding() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (worker.outstanding() != 0 && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertThat(worker.outstanding()).isZero();
    }

    private boolean acceptDraft(DealDraft draft) {
        return worker.submit(ack(draft));
    }

    private JournalAckCmd ack(DealDraft draft) {
        DealContext context = draft.context();
        return new JournalAckCmd(draft.sourceStripe(), List.of(
                new JournalAckCmd.JournalAckLeg(context.buyerOrderNo(), context.stockCode(), context.dealQty()),
                new JournalAckCmd.JournalAckLeg(context.sellerOrderNo(), context.stockCode(), context.dealQty())),
                context.dealSeq(), draft.traceId());
    }

    private void submit(OrderSnapshot snapshot) {
        assertThat(worker.submit(new MatchCommand.NewOrderCmd(snapshot, "trace-1"))).isTrue();
    }

    private OrderSnapshot snapshot(long id, String orderNo, Long userId, int direction,
                                   String price, long qty) {
        return new OrderSnapshot(id, orderNo, userId, STOCK, direction, new BigDecimal(price), qty, T0);
    }

    private BookOrder bookOrder(long id, String orderNo, Long userId, int direction,
                                String price, long qty) {
        return new BookOrder(id, orderNo, userId, STOCK, direction, new BigDecimal(price), qty, T0);
    }

    private OrderResponse response() {
        return new OrderResponse("B1", STOCK, 1, 1, new BigDecimal("10.00"), 100L,
                0L, BigDecimal.ZERO, BigDecimal.ZERO, 0L, BigDecimal.ZERO, 4,
                LocalDate.of(2026, 11, 13), null, null, T0);
    }
}
