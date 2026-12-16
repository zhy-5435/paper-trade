package com.stocksim.mq;

import com.stocksim.common.properties.MqProperties;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.engine.MatchStats;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.match.entity.DealRecord;
import com.stocksim.match.mapper.DealRecordMapper;
import com.stocksim.match.service.DealBookingService;
import com.stocksim.match.service.DealBookingTaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DealCompensateTaskTest {

    @Mock
    private DealRecordMapper dealRecordMapper;
    @Mock
    private DealBookingService bookingService;
    @Mock
    private DealBookingTaskService taskService;
    @Mock
    private DealMessageProducer producer;
    @Mock
    private MatchStats stats;

    private DealCompensateTask task;

    @BeforeEach
    void setUp() {
        task = new DealCompensateTask(dealRecordMapper, bookingService, taskService, producer, new MqProperties(),
                stats);
    }

    private DealRecord record(String dealNo) {
        DealRecord r = new DealRecord();
        r.setDealNo(dealNo);
        r.setDealSeq(1L);
        r.setStockCode("600000");
        r.setDealPrice(new BigDecimal("9.90"));
        r.setDealQty(100L);
        r.setDealAmount(new BigDecimal("990.00"));
        r.setBuyerOrderNo("B1");
        r.setSellerOrderNo("S1");
        r.setBuyerUserId(1L);
        r.setSellerUserId(2L);
        return r;
    }

    private DealBookingTask pending(String dealNo, int side) {
        DealBookingTask t = new DealBookingTask();
        t.setDealNo(dealNo);
        t.setSide(side);
        t.setStatus(DealBookingTask.STATUS_PENDING);
        return t;
    }

    @Test
    void aggregatesBothSidesIntoOneDealMessage() {
        when(taskService.selectPending(anyInt())).thenReturn(List.of(
                pending("D1", DealBookingTask.SIDE_BUY), pending("D1", DealBookingTask.SIDE_SELL)));
        when(dealRecordMapper.selectByDealNo("D1")).thenReturn(record("D1"));
        when(bookingService.alreadyBooked(anyString(), anyBoolean())).thenReturn(false);

        task.compensate();

        verify(producer, times(1)).syncSendDeal(any(DealContext.class));
    }

    @Test
    void selfHealsBookedSideAndSendsOnceForPendingSide() {
        when(taskService.selectPending(anyInt())).thenReturn(List.of(
                pending("D1", DealBookingTask.SIDE_BUY), pending("D1", DealBookingTask.SIDE_SELL)));
        when(dealRecordMapper.selectByDealNo("D1")).thenReturn(record("D1"));
        when(bookingService.alreadyBooked("D1", true)).thenReturn(true);
        when(bookingService.alreadyBooked("D1", false)).thenReturn(false);

        task.compensate();

        verify(taskService).markBooked("D1", true);
        verify(taskService, never()).markBooked("D1", false);
        verify(producer, times(1)).syncSendDeal(any(DealContext.class));
    }

    @Test
    void skipsTaskWhoseRecordMissing() {
        when(taskService.selectPending(anyInt())).thenReturn(List.of(pending("D1", DealBookingTask.SIDE_BUY)));
        when(dealRecordMapper.selectByDealNo("D1")).thenReturn(null);

        task.compensate();

        verify(producer, never()).syncSendDeal(any(DealContext.class));
    }

    @Test
    void oneSendFailureDoesNotBlockRemainingTasks() {
        when(taskService.selectPending(anyInt())).thenReturn(List.of(
                pending("D1", DealBookingTask.SIDE_BUY), pending("D2", DealBookingTask.SIDE_BUY)));
        when(dealRecordMapper.selectByDealNo("D1")).thenReturn(record("D1"));
        when(dealRecordMapper.selectByDealNo("D2")).thenReturn(record("D2"));
        when(bookingService.alreadyBooked(anyString(), eq(true))).thenReturn(false);
        doThrow(new IllegalStateException("MQ down"))
                .when(producer).syncSendDeal(any(DealContext.class));

        task.compensate();

        verify(producer, times(2)).syncSendDeal(any(DealContext.class));
    }

    @Test
    void triggersBackfillEveryRound() {
        when(taskService.backfill(anyInt())).thenReturn(2);
        when(taskService.selectPending(anyInt())).thenReturn(List.of());

        task.compensate();

        verify(taskService).backfill(200);
        verify(producer, never()).syncSendDeal(any(DealContext.class));
    }
}
