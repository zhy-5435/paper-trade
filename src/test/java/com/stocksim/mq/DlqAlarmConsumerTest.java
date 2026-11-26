package com.stocksim.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stocksim.common.alarm.AlertNotifier;
import com.stocksim.match.service.DealBookingTaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class DlqAlarmConsumerTest {

    private static final String BODY = "{\"dealNo\":\"D1\",\"dealSeq\":7,\"stockCode\":\"600000\","
            + "\"dealPrice\":9.90,\"dealQty\":100,\"buyerOrderNo\":\"B1\",\"sellerOrderNo\":\"S1\","
            + "\"buyerUserId\":1,\"sellerUserId\":2}";

    @Mock
    private DealBookingTaskService taskService;
    @Mock
    private AlertNotifier alertNotifier;

    private ObjectMapper objectMapper;
    private BuyDlqAlarmConsumer buyConsumer;
    private SellDlqAlarmConsumer sellConsumer;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        buyConsumer = new BuyDlqAlarmConsumer(objectMapper, taskService, alertNotifier);
        sellConsumer = new SellDlqAlarmConsumer(objectMapper, taskService, alertNotifier);
    }

    @Test
    void buyDlqMarksTaskFailedAndAlerts() {
        buyConsumer.onMessage(BODY);
        verify(taskService).markFailed(eq("D1"), eq(true), anyString());
        verify(alertNotifier).send(eq("成交记账死信（买方）"), eq(BODY));
    }

    @Test
    void sellDlqMarksTaskFailedAndAlerts() {
        sellConsumer.onMessage(BODY);
        verify(taskService).markFailed(eq("D1"), eq(false), anyString());
        verify(alertNotifier).send(eq("成交记账死信（卖方）"), eq(BODY));
    }

    @Test
    void unparsableBodyNeverThrowsNorMarks() {
        assertThatCode(() -> buyConsumer.onMessage("not-json")).doesNotThrowAnyException();
        verify(taskService, never()).markFailed(anyString(), anyBoolean(), anyString());
    }
}