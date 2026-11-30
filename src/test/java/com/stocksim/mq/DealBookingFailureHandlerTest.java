package com.stocksim.mq;

import com.stocksim.common.BizException;
import com.stocksim.common.BookingInvariantException;
import com.stocksim.common.ErrorCode;
import com.stocksim.common.alarm.AlertNotifier;
import com.stocksim.match.service.DealBookingTaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DealBookingFailureHandlerTest {

    @Mock
    private DealBookingTaskService taskService;
    @Mock
    private AlertNotifier alertNotifier;

    private DealBookingFailureHandler handler;

    @BeforeEach
    void setUp() {
        handler = new DealBookingFailureHandler(taskService, alertNotifier);
    }

    private static DataIntegrityViolationException checkViolation() {
        return new DataIntegrityViolationException("check",
                new SQLException("Check constraint 'chk_account_amount' is violated.", "HY000", 3819));
    }

    @Test
    void deterministicFailureMarkedFailedAlertedAndAcked() {
        when(taskService.markFailed(eq("D1"), eq(true), anyString())).thenReturn(true);
        assertThat(handler.handle("D1", true, checkViolation())).isTrue();
        verify(taskService).markFailed(eq("D1"), eq(true), anyString());
        verify(alertNotifier).send(anyString(), anyString());
    }

    @Test
    void invariantFailureIsDeterministicAndNeverRetried() {
        when(taskService.markFailed(eq("D1"), eq(false), anyString())).thenReturn(true);
        assertThat(handler.handle("D1", false, new BookingInvariantException("冻结不足"))).isTrue();
        verify(taskService).markFailed(eq("D1"), eq(false), anyString());
        verify(taskService, org.mockito.Mockito.never()).markFailure(anyString(), anyBoolean(), anyString());
        verify(alertNotifier).send(anyString(), anyString());
    }

    @Test
    void currentTransactionFailureMarksTaskAndAlerts() {
        when(taskService.markFailedInCurrentTransaction(eq("D1"), eq(true), anyString())).thenReturn(true);
        assertThat(handler.handleInCurrentTransaction("D1", true,
                new BookingInvariantException("冻结不足"))).isTrue();
        verify(taskService).markFailedInCurrentTransaction(eq("D1"), eq(true), anyString());
        verify(taskService, org.mockito.Mockito.never()).markFailed(anyString(), anyBoolean(), anyString());
        verify(alertNotifier).send(anyString(), anyString());
    }

    @Test
    void currentTransactionMarkerFailureDoesNotAcknowledge() {
        when(taskService.markFailedInCurrentTransaction(eq("D1"), eq(false), anyString())).thenReturn(false);
        assertThat(handler.handleInCurrentTransaction("D1", false,
                new BookingInvariantException("冻结不足"))).isFalse();
        verify(alertNotifier).send(anyString(), anyString());
    }

    @Test
    void duplicateDeliveryAfterSuccessfulBookingIsAcknowledgedWithoutAlertOrRetry() {
        when(taskService.markFailed(eq("D1"), eq(true), anyString())).thenReturn(false);
        when(taskService.isBooked("D1", true)).thenReturn(true);

        assertThat(handler.handle("D1", true, new BookingInvariantException("订单已终态"))).isTrue();

        verify(taskService).markFailed(eq("D1"), eq(true), anyString());
        verify(taskService).isBooked("D1", true);
        verify(taskService, org.mockito.Mockito.never()).markFailure(anyString(), anyBoolean(), anyString());
        verify(alertNotifier, org.mockito.Mockito.never()).send(anyString(), anyString());
    }

    @Test
    void retryableFailureKeepsRetrying() {
        BizException conflict = new BizException(ErrorCode.MATCH_CONFLICT, "订单CAS冲突，待重试");
        assertThat(handler.handle("D1", false, conflict)).isFalse();
        verify(taskService).markFailure(eq("D1"), eq(false), anyString());
    }

    @Test
    void markerFailureDoesNotAckAndStillAlerts() {
        doThrow(new IllegalStateException("db down"))
                .when(taskService).markFailed(eq("D1"), anyBoolean(), anyString());
        assertThat(handler.handle("D1", true, checkViolation())).isFalse();
        verify(alertNotifier).send(anyString(), anyString());
    }
}