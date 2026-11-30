package com.stocksim.match.service;

import com.stocksim.account.mapper.FundFlowMapper;
import com.stocksim.common.BizException;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.engine.MatchStats;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.match.entity.DealRecord;
import com.stocksim.match.mapper.DealBookingTaskMapper;
import com.stocksim.match.mapper.DealRecordMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DealBookingTaskServiceTest {

    @Mock
    private DealBookingTaskMapper taskMapper;
    @Mock
    private DealRecordMapper dealRecordMapper;
    @Mock
    private FundFlowMapper fundFlowMapper;
    @Mock
    private MatchStats stats;

    private DealBookingTaskService service;

    @BeforeEach
    void setUp() {
        service = new DealBookingTaskService(taskMapper, dealRecordMapper, fundFlowMapper, stats);
    }

    private DealContext ctx() {
        return new DealContext("D1", 7L, "600000", new BigDecimal("9.90"), 100, "B1", "S1", 1L, 2L);
    }

    private DealRecord record() {
        DealRecord r = new DealRecord();
        r.setDealNo("D1");
        r.setDealSeq(7L);
        r.setStockCode("600000");
        r.setDealPrice(new BigDecimal("9.90"));
        r.setDealQty(100L);
        r.setBuyerOrderNo("B1");
        r.setSellerOrderNo("S1");
        r.setBuyerUserId(1L);
        r.setSellerUserId(2L);
        return r;
    }

    @Test
    void createTasksInsertsBothSidesPending() {
        service.createTasks(ctx());
        ArgumentCaptor<DealBookingTask> captor = ArgumentCaptor.forClass(DealBookingTask.class);
        verify(taskMapper, times(2)).insert(captor.capture());
        List<DealBookingTask> inserted = captor.getAllValues();
        assertThat(inserted).extracting(DealBookingTask::getSide)
                .containsExactly(DealBookingTask.SIDE_BUY, DealBookingTask.SIDE_SELL);
        assertThat(inserted).extracting(DealBookingTask::getOrderNo).containsExactly("B1", "S1");
        assertThat(inserted).extracting(DealBookingTask::getUserId).containsExactly(1L, 2L);
        assertThat(inserted).allSatisfy(t -> {
            assertThat(t.getDealNo()).isEqualTo("D1");
            assertThat(t.getStatus()).isEqualTo(DealBookingTask.STATUS_PENDING);
        });
    }

    @Test
    void createTasksIgnoresDuplicateRows() {
        when(taskMapper.insert(any(DealBookingTask.class)))
                .thenThrow(new DuplicateKeyException("uk_deal_side"))
                .thenReturn(1);
        service.createTasks(ctx());
        verify(taskMapper, times(2)).insert(any(DealBookingTask.class));
    }

    @Test
    void markBookedMapsSide() {
        service.markBooked("D1", true);
        service.markBooked("D1", false);
        verify(taskMapper).markBooked("D1", DealBookingTask.SIDE_BUY);
        verify(taskMapper).markBooked("D1", DealBookingTask.SIDE_SELL);
    }

    @Test
    void isBookedReflectsTaskState() {
        DealBookingTask booked = new DealBookingTask();
        booked.setStatus(DealBookingTask.STATUS_BOOKED);
        DealBookingTask failed = new DealBookingTask();
        failed.setStatus(DealBookingTask.STATUS_FAILED);
        when(taskMapper.selectOne(any())).thenReturn(booked, failed, null);

        assertThat(service.isBooked("D1", true)).isTrue();
        assertThat(service.isBooked("D1", false)).isFalse();
        assertThat(service.isBooked("D2", true)).isFalse();
    }

    @Test
    void markBookedEmitsOnlyAfterTransactionCommit() {
        when(taskMapper.markBooked("D1", DealBookingTask.SIDE_BUY)).thenReturn(1);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            service.markBooked("D1", true);
            verify(stats, never()).recordBookingCommitted("D1", DealBookingTask.SIDE_BUY);
            TransactionSynchronizationManager.getSynchronizations().get(0).afterCommit();
            verify(stats).recordBookingCommitted("D1", DealBookingTask.SIDE_BUY);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void duplicateMarkBookedDoesNotEmit() {
        when(taskMapper.markBooked("D1", DealBookingTask.SIDE_SELL)).thenReturn(0);
        service.markBooked("D1", false);
        verify(stats, never()).recordBookingCommitted("D1", DealBookingTask.SIDE_SELL);
    }

    @Test
    void failureReasonTruncatedTo200() {
        String longReason = "x".repeat(500);
        service.markFailure("D1", true, longReason);
        verify(taskMapper).recordFailure(eq("D1"), eq(DealBookingTask.SIDE_BUY), eq("x".repeat(200)));
        service.markFailed("D1", false, longReason);
        verify(taskMapper).markFailed(eq("D1"), eq(DealBookingTask.SIDE_SELL), eq("x".repeat(200)));
    }

    @Test
    void backfillDerivesStatusFromExistingFlow() {
        when(dealRecordMapper.selectWithoutBookingTask(200)).thenReturn(List.of(record()));
        // 买方流水已存在（已记账），卖方缺失（待记账）
        when(fundFlowMapper.selectCount(any())).thenReturn(1L, 0L);
        int count = service.backfill(200);
        assertThat(count).isEqualTo(1);
        ArgumentCaptor<DealBookingTask> captor = ArgumentCaptor.forClass(DealBookingTask.class);
        verify(taskMapper, times(2)).insert(captor.capture());
        assertThat(captor.getAllValues()).extracting(DealBookingTask::getStatus)
                .containsExactly(DealBookingTask.STATUS_BOOKED, DealBookingTask.STATUS_PENDING);
    }

    @Test
    void resetForRetryRejectsNonFailedTask() {
        when(taskMapper.resetForRetry("D1", DealBookingTask.SIDE_BUY)).thenReturn(0);
        assertThatThrownBy(() -> service.resetForRetry("D1", true)).isInstanceOf(BizException.class);
        verify(dealRecordMapper, never()).selectByDealNo(anyString());
    }

    @Test
    void resetForRetryReturnsDealRecord() {
        when(taskMapper.resetForRetry("D1", DealBookingTask.SIDE_SELL)).thenReturn(1);
        when(dealRecordMapper.selectByDealNo("D1")).thenReturn(record());
        assertThat(service.resetForRetry("D1", false).getDealNo()).isEqualTo("D1");
    }

    @Test
    void checkConstraintViolationIsDeterministic() {
        SQLException check = new SQLException("Check constraint 'chk_account_amount' is violated.", "HY000", 3819);
        assertThat(DealBookingTaskService.isDeterministicFailure(
                new DataIntegrityViolationException("check", check))).isTrue();
        assertThat(DealBookingTaskService.isDeterministicFailure(
                new DataIntegrityViolationException("dup",
                        new SQLException("Duplicate entry", "23000", 1062)))).isFalse();
        assertThat(DealBookingTaskService.isDeterministicFailure(
                new BizException(com.stocksim.common.ErrorCode.MATCH_CONFLICT, "订单CAS冲突"))).isFalse();
        assertThat(DealBookingTaskService.isDeterministicFailure(
                new com.stocksim.common.BookingInvariantException("冻结不足"))).isTrue();
        assertThat(DealBookingTaskService.isDeterministicFailure(new RuntimeException(new SQLException("x", "HY000", 3819)))).isTrue();
    }
}