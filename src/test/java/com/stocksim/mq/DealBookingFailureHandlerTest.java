package com.stocksim.mq;

import com.stocksim.common.BizException;
import com.stocksim.common.ErrorCode;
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

@ExtendWith(MockitoExtension.class)
class DealBookingFailureHandlerTest {

    @Mock
    private DealBookingTaskService taskService;

    private DealBookingFailureHandler handler;

    @BeforeEach
    void setUp() {
        handler = new DealBookingFailureHandler(taskService);
    }

    private static DataIntegrityViolationException checkViolation() {
        return new DataIntegrityViolationException("check",
                new SQLException("Check constraint 'chk_account_amount' is violated.", "HY000", 3819));
    }

    @Test
    void deterministicFailureMarkedFailedAndAcked() {
        assertThat(handler.handle("D1", true, checkViolation())).isTrue();
        verify(taskService).markFailed(eq("D1"), eq(true), anyString());
    }

    @Test
    void retryableFailureKeepsRetrying() {
        BizException conflict = new BizException(ErrorCode.MATCH_CONFLICT, "订单CAS冲突，待重试");
        assertThat(handler.handle("D1", false, conflict)).isFalse();
        verify(taskService).markFailure(eq("D1"), eq(false), anyString());
    }

    @Test
    void markerFailureDoesNotMaskOriginalException() {
        doThrow(new IllegalStateException("db down"))
                .when(taskService).markFailed(eq("D1"), anyBoolean(), anyString());
        assertThat(handler.handle("D1", true, checkViolation())).isTrue();
    }
}