package com.stocksim.match.engine;

import com.stocksim.common.properties.MatchProperties;
import com.stocksim.match.entity.DealBookingTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class MatchStatsTest {

    @Test
    void recordsFourLatencyMetricsAndRemovesCompletedDeal() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MatchProperties properties = new MatchProperties();
        MatchStats stats = new MatchStats(registry, properties);

        stats.recordAccept(stats.startAccept(), true);
        stats.recordAcceptPure(stats.startAcceptPure(), true);
        stats.recordAcceptValidate(stats.startAcceptValidate(), true);
        stats.recordAcceptAccount(stats.startAcceptAccount(), true);
        stats.recordAcceptDispatch(stats.startAcceptDispatch(), true);
        stats.recordLoop(stats.startLoop());
        stats.recordFactCommit("D1", stats.startFactCommit(), "success");
        assertThat(registry.get("match.pending.bookings").gauge().value()).isEqualTo(1);

        stats.recordBookingCommitted("D1", DealBookingTask.SIDE_BUY);
        stats.recordBookingCommitted("D1", DealBookingTask.SIDE_BUY);
        stats.recordBookingCommitted("D1", DealBookingTask.SIDE_SELL);

        assertThat(registry.get("match.accept.latency").tags("mode", "striped", "outcome", "success").timer().count()).isEqualTo(1);
        assertThat(registry.get("match.accept.pure.latency").tags("mode", "striped", "outcome", "success").timer().count()).isEqualTo(1);
        assertThat(registry.get("match.accept.validate.latency").tags("mode", "striped", "outcome", "success").timer().count()).isEqualTo(1);
        assertThat(registry.get("match.accept.account.latency").tags("mode", "striped", "outcome", "success").timer().count()).isEqualTo(1);
        assertThat(registry.get("match.accept.dispatch.latency").tags("mode", "striped", "outcome", "success").timer().count()).isEqualTo(1);
        assertThat(registry.get("match.loop.latency").tags("mode", "striped").timer().count()).isEqualTo(1);
        assertThat(registry.get("deal.fact.commit.latency").tags("mode", "striped", "outcome", "success").timer().count()).isEqualTo(1);
        assertThat(registry.get("booking.lag").tags("mode", "striped", "side", "buy").timer().count()).isEqualTo(1);
        assertThat(registry.get("booking.lag").tags("mode", "striped", "side", "sell").timer().count()).isEqualTo(1);
        assertThat(registry.get("match.accept.latency").tags("mode", "striped", "outcome", "success")
                .timer().takeSnapshot().percentileValues()).hasSize(3);
        assertThat(registry.get("match.pending.bookings").gauge().value()).isZero();
    }

    @Test
    void duplicateFactDoesNotCreatePendingBooking() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MatchStats stats = new MatchStats(registry, new MatchProperties());

        stats.recordFactCommit("D1", stats.startFactCommit(), "duplicate");
        stats.recordBookingCommitted("D1", DealBookingTask.SIDE_BUY);

        assertThat(registry.get("deal.fact.commit.latency").tags("mode", "striped", "outcome", "duplicate").timer().count()).isEqualTo(1);
        assertThat(registry.get("match.pending.bookings").gauge().value()).isZero();
        assertThat(registry.get("booking.lag").tags("mode", "striped", "side", "buy").timer().count()).isZero();
        assertThat(registry.get("booking.lag").tags("mode", "striped", "side", "sell").timer().count()).isZero();
    }

    @Test
    void duplicateBatchRegistersPendingBookingForUncertainCommit() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MatchStats stats = new MatchStats(registry, new MatchProperties());

        stats.recordFactCommitBatch(List.of("D1", "D2", "D3"), stats.startFactCommit(), "duplicate");

        assertThat(registry.get("match.pending.bookings").gauge().value()).isEqualTo(3);
        assertThat(registry.get("match.journal.batch.size").gauge().value()).isEqualTo(3);
    }

    @Test
    void attributesBookingLagToDeliveryQueueProcessingAndBackoff() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MatchStats stats = new MatchStats(registry, new MatchProperties());
        stats.recordFactCommit("D1", stats.startFactCommit(), "success");
        long sentAt = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(5);
        stats.recordBookingSendStarted("D1", DealBookingTask.SIDE_BUY, sentAt);
        stats.recordBookingSendFinished("D1", DealBookingTask.SIDE_BUY, sentAt);

        stats.beginBookingAttempt("D1", DealBookingTask.SIDE_BUY);
        stats.recordBookingCommitted("D1", DealBookingTask.SIDE_BUY);
        stats.finishBookingAttempt();

        assertThat(registry.get("booking.delivery.latency").tags("side", "buy").timer().count()).isEqualTo(1);
        assertThat(registry.get("booking.queue.lag").tags("side", "buy").timer().count()).isEqualTo(1);
        assertThat(registry.get("booking.processing.latency").tags("side", "buy").timer().count()).isEqualTo(1);
        assertThat(registry.get("booking.retry.backoff").tags("side", "buy").timer().count()).isEqualTo(1);
    }

    @Test
    void failedAttemptProcessingIsAccumulatedBeforeRetrySuccess() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MatchStats stats = new MatchStats(registry, new MatchProperties());
        stats.recordFactCommit("D1", stats.startFactCommit(), "success");
        long sentAt = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(5);
        stats.recordBookingSendStarted("D1", DealBookingTask.SIDE_BUY, sentAt);
        stats.recordBookingSendFinished("D1", DealBookingTask.SIDE_BUY, sentAt);

        stats.beginBookingAttempt("D1", DealBookingTask.SIDE_BUY);
        stats.finishBookingAttempt();
        stats.beginBookingAttempt("D1", DealBookingTask.SIDE_BUY);
        stats.recordBookingCommitted("D1", DealBookingTask.SIDE_BUY);
        stats.finishBookingAttempt();

        assertThat(registry.get("booking.queue.lag").tags("side", "buy").timer().count()).isEqualTo(1);
        assertThat(registry.get("booking.processing.latency").tags("side", "buy").timer().count()).isEqualTo(1);
        assertThat(registry.get("booking.retry.backoff").tags("side", "buy").timer().count()).isEqualTo(1);
        assertThat(registry.get("match.pending.bookings").gauge().value()).isEqualTo(1);
    }
}
