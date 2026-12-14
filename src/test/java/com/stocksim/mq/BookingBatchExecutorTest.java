package com.stocksim.mq;

import com.stocksim.common.properties.BookingBatchProperties;
import com.stocksim.common.properties.MqProperties;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.engine.MatchStats;
import com.stocksim.match.service.DealBookingBatchService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BookingBatchExecutorTest {

    @Mock
    private DealBookingBatchService batchService;
    @Mock
    private MatchStats stats;

    private BookingBatchProperties properties;
    private MqTestHooks hooks;
    private BookingBatchExecutor executor;

    @BeforeEach
    void setUp() {
        properties = new BookingBatchProperties();
        properties.setMaxSize(16);
        properties.setMaxWaitMs(100);
        properties.setQueueCapacity(64);
        properties.setRetryAttempts(2);
        properties.setRetryBackoffMs(1);
        properties.setIdleTimeoutMs(60_000);
        MqProperties mqProperties = new MqProperties();
        mqProperties.setTestMode(true);
        hooks = new MqTestHooks(mqProperties);
        executor = new BookingBatchExecutor(properties, batchService, stats, provider(hooks));
    }

    @AfterEach
    void tearDown() {
        hooks.resumeBatchFlush();
    }

    @Test
    void flushesBatchSortedByDealSeq() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        doAnswer(invocation -> {
            done.countDown();
            return null;
        }).when(batchService).bookBatch(anyList());

        // 用 flush 门控消除「首笔先被 lane 取走」的竞态：两笔都入队后再放行
        properties.setMaxWaitMs(500);
        hooks.pauseBatchFlush();
        assertThat(executor.submit(deal("D2", 2L))).isTrue();
        assertThat(executor.submit(deal("D1", 1L))).isTrue();
        assertThat(hooks.awaitBatchFlushPaused(2000)).isTrue();
        hooks.resumeBatchFlush();
        assertThat(done.await(2, TimeUnit.SECONDS)).isTrue();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DealContext>> captor = ArgumentCaptor.forClass(List.class);
        verify(batchService).bookBatch(captor.capture());
        assertThat(captor.getValue()).extracting(DealContext::dealNo).containsExactly("D1", "D2");
        verify(stats).recordBatchSize(2);
        verify(stats, times(2)).recordEnqueueCommit(org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void rejectsSubmitWhenQueueFull() throws Exception {
        properties.setQueueCapacity(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return null;
        }).when(batchService).bookBatch(anyList());

        assertThat(executor.submit(deal("D1", 1L))).isTrue();
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(executor.submit(deal("D2", 2L))).isTrue();
        assertThat(executor.submit(deal("D3", 3L))).isFalse();
        release.countDown();
        verify(stats, after(2000).times(1)).batchEnqueue(false);
    }

    @Test
    void retriesBatchOnTransientFailureUntilSuccess() {
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(invocation -> {
            if (attempts.incrementAndGet() <= 2) {
                throw new IllegalStateException("deadlock-ish");
            }
            return null;
        }).when(batchService).bookBatch(anyList());

        assertThat(executor.submit(deal("D1", 1L))).isTrue();

        verify(batchService, after(2000).times(3)).bookBatch(anyList());
        verify(stats, times(2)).batchRetry();
        verify(stats, org.mockito.Mockito.never()).batchDropped();
    }

    @Test
    void dropsBatchAfterRetryBudgetExhausted() {
        doAnswer(invocation -> {
            throw new IllegalStateException("persistent");
        }).when(batchService).bookBatch(anyList());

        assertThat(executor.submit(deal("D1", 1L))).isTrue();

        verify(batchService, after(2000).times(3)).bookBatch(anyList());
        verify(stats, after(2000).times(1)).batchDropped();
    }

    @Test
    void pausedFlushDedupesInflightRedeliveryWithoutRequeue() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            release.await(5, TimeUnit.SECONDS);
            return null;
        }).doAnswer(invocation -> null).when(batchService).bookBatch(anyList());

        hooks.pauseBatchFlush();
        assertThat(executor.submit(deal("D1", 1L))).isTrue();
        assertThat(hooks.awaitBatchFlushPaused(2000)).isTrue();
        // ACK 已完成但批次尚未提交：在途重复通知直接 ACK 去重，不再入队；后续成交继续排队
        assertThat(executor.submit(deal("D1", 1L))).isTrue();
        assertThat(executor.submit(deal("D2", 2L))).isTrue();
        verify(stats).batchDuplicateInflight();
        release.countDown();
        hooks.resumeBatchFlush();

        verify(batchService, after(3000).times(2)).bookBatch(anyList());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DealContext>> captor = ArgumentCaptor.forClass(List.class);
        verify(batchService, times(2)).bookBatch(captor.capture());
        List<List<DealContext>> calls = captor.getAllValues();
        assertThat(calls.get(0)).extracting(DealContext::dealNo).containsExactly("D1");
        assertThat(calls.get(1)).extracting(DealContext::dealNo).containsExactly("D2");
    }

    @Test
    void inflightRemovedAfterCommitAllowsCompensationRequeue() throws Exception {
        CountDownLatch firstDone = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        doAnswer(invocation -> {
            firstDone.countDown();
            return null;
        }).doAnswer(invocation -> {
            secondDone.countDown();
            return null;
        }).when(batchService).bookBatch(anyList());

        assertThat(executor.submit(deal("D1", 1L))).isTrue();
        assertThat(firstDone.await(2, TimeUnit.SECONDS)).isTrue();
        // 提交完成后 inflight 清理存在微小窗口：轮询重投直至再次真正入队（去重期间的重投是无害 ACK）
        assertThat(resubmitUntilProcessed(deal("D1", 1L), secondDone)).isTrue();
        verify(batchService, after(1000).atLeast(2)).bookBatch(anyList());
    }

    @Test
    void inflightRemovedAfterDropAllowsCompensationRequeue() throws Exception {
        CountDownLatch dropped = new CountDownLatch(1);
        CountDownLatch requeued = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() > 3) {
                requeued.countDown();
                return null;
            }
            throw new IllegalStateException("persistent");
        }).when(batchService).bookBatch(anyList());
        doAnswer(invocation -> {
            dropped.countDown();
            return null;
        }).when(stats).batchDropped();

        assertThat(executor.submit(deal("D1", 1L))).isTrue();
        assertThat(dropped.await(3, TimeUnit.SECONDS)).isTrue();
        // 重试耗尽丢弃后 inflight 已移除：补偿重发同一 dealNo 可重新入队恢复
        assertThat(resubmitUntilProcessed(deal("D1", 1L), requeued)).isTrue();
    }

    /** 轮询重投同一 dealNo，直到它越过在途去重被真正处理（或超时失败）。 */
    private boolean resubmitUntilProcessed(DealContext ctx, CountDownLatch processed) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            if (processed.await(50, TimeUnit.MILLISECONDS)) {
                return true;
            }
            executor.submit(ctx);
        }
        return processed.getCount() == 0;
    }

    private static DealContext deal(String dealNo, long seq) {
        return new DealContext(dealNo, seq, "600000", new BigDecimal("10.00"), 100,
                "B1", "S1", 10L, 20L);
    }

    private static ObjectProvider<MqTestHooks> provider(MqTestHooks hooks) {
        return new ObjectProvider<>() {
            @Override
            public MqTestHooks getObject() {
                return hooks;
            }

            @Override
            public MqTestHooks getObject(Object... args) {
                return hooks;
            }

            @Override
            public MqTestHooks getIfAvailable() {
                return hooks;
            }

            @Override
            public MqTestHooks getIfUnique() {
                return hooks;
            }
        };
    }
}
