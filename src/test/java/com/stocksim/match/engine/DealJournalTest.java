package com.stocksim.match.engine;

import com.stocksim.common.alarm.AlertNotifier;
import com.stocksim.common.properties.MatchProperties;
import com.stocksim.common.properties.PerfProperties;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.match.entity.DealRecord;
import com.stocksim.match.mapper.DealBookingTaskMapper;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.match.notify.JournalDealNotifier;
import com.stocksim.order.mapper.TradeOrderMapper;
import com.stocksim.stock.mapper.StockQuoteMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;

@ExtendWith(MockitoExtension.class)
class DealJournalTest {

    private static final String STOCK = "600000";

    @Mock
    private DealRecordMapper dealRecordMapper;
    @Mock
    private DealBookingTaskMapper bookingTaskMapper;
    @Mock
    private TradeOrderMapper tradeOrderMapper;
    @Mock
    private StockQuoteMapper stockQuoteMapper;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Mock
    private MatchStats stats;
    @Mock
    private JournalDealNotifier notifier;
    @Mock
    private AlertNotifier alertNotifier;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private ObjectProvider<MatchTestHooks> testHooksProvider;

    private MatchProperties properties;
    private PerfProperties perfProperties;
    private MatchTestHooks testHooks;
    private DealJournal journal;
    private final List<JournalAckCmd> acks = new CopyOnWriteArrayList<>();
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> haltReason = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        properties = new MatchProperties();
        perfProperties = new PerfProperties();
        properties.getJournal().setBatchSize(4);
        properties.getJournal().setLingerMs(0);
        properties.getJournal().setQueueCapacity(16);
        properties.getJournal().setRetry(1);
        testHooks = new MatchTestHooks();
        when(testHooksProvider.getIfAvailable()).thenReturn(testHooks);
        lenient().when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction((TransactionStatus) null);
        });
        lenient().when(tradeOrderMapper.touchOpenOrder(anyString())).thenReturn(1);
        lenient().when(dealRecordMapper.insertBatch(anyList())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());
        lenient().when(bookingTaskMapper.insertBatch(anyList())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());
        lenient().when(stockQuoteMapper.accumulateDeal(anyString(), anyLong(), any())).thenReturn(1);
        lenient().when(dealRecordMapper.selectExistingDealNos(anyList())).thenReturn(List.of());
        journal = new DealJournal(properties, perfProperties, dealRecordMapper, bookingTaskMapper, tradeOrderMapper,
                stockQuoteMapper, transactionTemplate, stats, notifier, alertNotifier, eventPublisher, testHooksProvider);
        journal.setAckSink(command -> {
            acks.add(command);
            events.add("ack");
            return true;
        });
        journal.setHaltHandler(reason -> haltReason.set(reason));
    }

    @AfterEach
    void tearDown() {
        journal.stop();
    }

    @Test
    void commitsRecordsTasksAndAggregatedQuoteInOneTransaction() {
        testHooks.pauseJournal();
        assertThat(journal.start()).isTrue();
        assertThat(journal.offer(draft("D1", 1, 0, "B1", "S1", 100))).isTrue();
        assertThat(journal.offer(draft("D2", 2, 0, "B2", "S2", 50))).isTrue();
        testHooks.resumeJournal();

        assertThat(journal.awaitIdle(2_000)).isTrue();

        ArgumentCaptor<List<DealRecord>> records = listCaptor();
        ArgumentCaptor<List<DealBookingTask>> tasks = listCaptor();
        verify(dealRecordMapper).insertBatch(records.capture());
        verify(bookingTaskMapper).insertBatch(tasks.capture());
        assertThat(records.getValue()).extracting(DealRecord::getDealNo).containsExactly("D1", "D2");
        assertThat(tasks.getValue()).hasSize(4)
                .extracting(DealBookingTask::getSide)
                .containsExactly(DealBookingTask.SIDE_BUY, DealBookingTask.SIDE_SELL,
                        DealBookingTask.SIDE_BUY, DealBookingTask.SIDE_SELL);
        verify(stockQuoteMapper).accumulateDeal(STOCK, 150L, new BigDecimal("1500.00"));
        verify(eventPublisher).publishEvent(org.mockito.ArgumentMatchers.<Object>argThat(
                e -> e instanceof com.stocksim.stock.event.QuoteChangedEvent q && STOCK.equals(q.stockCode())));
        InOrder order = inOrder(tradeOrderMapper, dealRecordMapper, bookingTaskMapper, stockQuoteMapper);
        order.verify(tradeOrderMapper).touchOpenOrder("B1");
        order.verify(tradeOrderMapper).touchOpenOrder("B2");
        order.verify(tradeOrderMapper).touchOpenOrder("S1");
        order.verify(tradeOrderMapper).touchOpenOrder("S2");
        order.verify(dealRecordMapper).insertBatch(anyList());
        order.verify(bookingTaskMapper).insertBatch(anyList());
        order.verify(stockQuoteMapper).accumulateDeal(eq(STOCK), eq(150L), any());
        assertThat(haltReason.get()).isNull();
    }

    @Test
    void notifiesEveryDealBeforeSendingSourceStripeAcks() {
        doAnswer(inv -> {
            events.add("notify");
            return null;
        }).when(notifier).onDealCommitted(any(), any());
        testHooks.pauseJournal();
        journal.start();
        journal.offer(draft("D1", 1, 0, "B1", "S1", 100));
        journal.offer(draft("D2", 2, 1, "B2", "S2", 50));
        testHooks.resumeJournal();

        assertThat(journal.awaitIdle(2_000)).isTrue();

        assertThat(events).containsExactly("notify", "notify", "ack", "ack");
        assertThat(acks).hasSize(2);
        assertThat(acks).extracting(JournalAckCmd::sourceStripe).containsExactly(0, 1);
        assertThat(acks).extracting(JournalAckCmd::maxSeq).containsExactly(1L, 2L);
        assertThat(acks.get(0).legs()).hasSize(2);
    }

    @Test
    void retriesNonexistentBatchWithSameDealNumbers() {
        when(dealRecordMapper.insertBatch(anyList()))
                .thenThrow(new IllegalStateException("commit failed"))
                .thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());
        runSingle(draft("D1", 1, 0, "B1", "S1", 100));

        ArgumentCaptor<List<DealRecord>> records = listCaptor();
        verify(dealRecordMapper, times(2)).insertBatch(records.capture());
        assertThat(records.getAllValues()).allSatisfy(batch ->
                assertThat(batch).extracting(DealRecord::getDealNo).containsExactly("D1"));
        verify(dealRecordMapper).selectExistingDealNos(List.of("D1"));
        verify(notifier).onDealCommitted(any(), any());
        assertThat(acks).hasSize(1);
        assertThat(haltReason.get()).isNull();
    }

    @Test
    void allExistingAfterUncertainCommitContinuesWithoutReinsert() {
        when(dealRecordMapper.insertBatch(anyList())).thenThrow(new IllegalStateException("ack lost"));
        when(dealRecordMapper.selectExistingDealNos(anyList())).thenReturn(List.of("D1"));
        runSingle(draft("D1", 1, 0, "B1", "S1", 100));

        verify(dealRecordMapper).insertBatch(anyList());
        verify(notifier).onDealCommitted(any(), any());
        assertThat(acks).hasSize(1);
        assertThat(haltReason.get()).isNull();
    }

    @Test
    void partialExistenceTriggersAlertAndFailStop() {
        when(dealRecordMapper.insertBatch(anyList())).thenThrow(new IllegalStateException("partial"));
        when(dealRecordMapper.selectExistingDealNos(anyList())).thenReturn(List.of("D1"));
        testHooks.pauseJournal();
        journal.start();
        journal.offer(draft("D1", 1, 0, "B1", "S1", 100));
        journal.offer(draft("D2", 2, 0, "B2", "S2", 50));
        testHooks.resumeJournal();

        assertThat(journal.awaitIdle(2_000)).isTrue();

        assertThat(journal.isHalted()).isTrue();
        assertThat(haltReason.get()).contains("部分存在");
        verify(alertNotifier).send(eq("DealJournal fail-stop"), anyString());
        verifyNoInteractions(notifier);
        assertThat(acks).isEmpty();
    }

    @Test
    void retryExhaustionTriggersFailStopWithSameIds() {
        when(dealRecordMapper.insertBatch(anyList())).thenThrow(new IllegalStateException("still failing"));
        runSingle(draft("D1", 1, 0, "B1", "S1", 100));

        verify(dealRecordMapper, times(2)).insertBatch(anyList());
        verify(dealRecordMapper, times(2)).selectExistingDealNos(List.of("D1"));
        assertThat(journal.isHalted()).isTrue();
        assertThat(haltReason.get()).contains("重试耗尽");
        verifyNoInteractions(notifier);
    }

    @Test
    void existenceQueryFailureRetriesSameBatchThenCommits() {
        when(dealRecordMapper.insertBatch(anyList()))
                .thenThrow(new IllegalStateException("commit failed"))
                .thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());
        when(dealRecordMapper.selectExistingDealNos(anyList()))
                .thenThrow(new IllegalStateException("query failed"))
                .thenReturn(List.of());
        runSingle(draft("D1", 1, 0, "B1", "S1", 100));

        verify(dealRecordMapper, times(2)).insertBatch(anyList());
        verify(dealRecordMapper).selectExistingDealNos(List.of("D1"));
        assertThat(acks).hasSize(1);
        assertThat(haltReason.get()).isNull();
    }

    @Test
    void notificationFailureDoesNotPreventAck() {
        doThrow(new IllegalStateException("mq unavailable")).when(notifier).onDealCommitted(any(), any());
        runSingle(draft("D1", 1, 0, "B1", "S1", 100));

        assertThat(acks).hasSize(1);
        assertThat(haltReason.get()).isNull();
    }

    @Test
    void stopDrainsInFlightBatchBeforeReturning() throws Exception {
        testHooks.pauseJournal();
        journal.start();
        assertThat(journal.offer(draft("D1", 1, 0, "B1", "S1", 100))).isTrue();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var stopped = executor.submit(journal::stop);
            assertThatThrownBy(() -> stopped.get(100, TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            testHooks.resumeJournal();
            stopped.get(2, TimeUnit.SECONDS);
            verify(dealRecordMapper).insertBatch(anyList());
            assertThat(journal.pending()).isZero();
            assertThat(acks).hasSize(1);
        } finally {
            testHooks.resumeJournal();
            executor.shutdownNow();
        }
    }

    @Test
    void stopReleasesPausedAckWithoutFailStopAfterCommit() throws Exception {
        testHooks.pauseAck();
        journal.start();
        assertThat(journal.offer(draft("D1", 1, 0, "B1", "S1", 100))).isTrue();
        assertThat(testHooks.awaitAckPaused(2_000)).isTrue();
        verify(dealRecordMapper).insertBatch(anyList());

        long started = System.nanoTime();
        journal.stop();

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(2_000);
        assertThat(journal.pending()).isZero();
        assertThat(acks).isEmpty();
        assertThat(journal.isHalted()).isFalse();
        assertThat(haltReason.get()).isNull();
        testHooks.resumeAck();
    }

    @Test
    void ackBackpressureExhaustionTriggersFailStopAfterCommit() {
        journal.setAckSink(command -> false);
        runSingle(draft("D1", 1, 0, "B1", "S1", 100));

        verify(notifier).onDealCommitted(any(), any());
        assertThat(journal.isHalted()).isTrue();
        assertThat(haltReason.get()).contains("Ack 无法送达");
    }

    @Test
    void pauseKeepsDraftsOutOfDatabaseUntilResumed() throws Exception {
        testHooks.pauseJournal();
        journal.start();
        journal.offer(draft("D1", 1, 0, "B1", "S1", 100));
        Thread.sleep(30);

        verifyNoInteractions(dealRecordMapper, bookingTaskMapper, tradeOrderMapper, stockQuoteMapper, notifier);
        assertThat(journal.pending()).isEqualTo(1);

        testHooks.resumeJournal();
        assertThat(journal.awaitIdle(2_000)).isTrue();
        verify(dealRecordMapper).insertBatch(anyList());
    }

    @Test
    void queueIsBoundedAndRejectsBeforeStart() {
        properties.getJournal().setQueueCapacity(1);
        DealJournal bounded = new DealJournal(properties, perfProperties, dealRecordMapper, bookingTaskMapper, tradeOrderMapper,
                stockQuoteMapper, transactionTemplate, stats, notifier, alertNotifier, eventPublisher, testHooksProvider);
        assertThat(bounded.offer(draft("D1", 1, 0, "B1", "S1", 100))).isFalse();
    }

    @Test
    void batchOpenLockUsesSingleBulkLockWhenEnabled() {
        perfProperties.setJournalBatchOpenLock(true);
        when(tradeOrderMapper.lockOpenOrders(anyCollection()))
                .thenReturn(List.of("B1", "S1"));

        runSingle(draft("D1", 1, 0, "B1", "S1", 100));

        verify(tradeOrderMapper).lockOpenOrders(anyCollection());
        verify(tradeOrderMapper, never()).touchOpenOrder(anyString());
        assertThat(haltReason.get()).isNull();
    }

    @Test
    void batchOpenLockMismatchRetriesThenFailStops() {
        perfProperties.setJournalBatchOpenLock(true);
        when(tradeOrderMapper.lockOpenOrders(anyCollection())).thenReturn(List.of("B1"));

        testHooks.pauseJournal();
        journal.start();
        journal.offer(draft("D1", 1, 0, "B1", "S1", 100));
        testHooks.resumeJournal();
        journal.awaitIdle(3_000);

        assertThat(haltReason.get()).contains("重试耗尽");
        verify(dealRecordMapper, never()).insertBatch(anyList());
        verify(bookingTaskMapper, never()).insertBatch(anyList());
    }

    private void runSingle(DealDraft draft) {
        testHooks.pauseJournal();
        journal.start();
        assertThat(journal.offer(draft)).isTrue();
        testHooks.resumeJournal();
        assertThat(journal.awaitIdle(2_000)).isTrue();
    }

    private DealDraft draft(String dealNo, long seq, int stripe, String buyOrder, String sellOrder, long qty) {
        return new DealDraft(new DealContext(dealNo, seq, STOCK, new BigDecimal("10.00"), qty,
                buyOrder, sellOrder, 1L, 2L), stripe, "trace-" + dealNo);
    }

    @SuppressWarnings("unchecked")
    private <T> ArgumentCaptor<List<T>> listCaptor() {
        return ArgumentCaptor.forClass(List.class);
    }
}
