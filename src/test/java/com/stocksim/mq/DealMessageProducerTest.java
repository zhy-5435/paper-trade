package com.stocksim.mq;

import com.stocksim.common.properties.MatchProperties;
import com.stocksim.common.properties.MqProperties;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.engine.MatchStats;
import org.apache.rocketmq.client.producer.SendCallback;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.RocketMQHeaders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.Message;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class DealMessageProducerTest {

    @Mock
    private RocketMQTemplate rocketMQTemplate;
    @Mock
    private MatchStats stats;

    private MqProperties mqProperties;
    private MatchProperties matchProperties;
    private DealMessageProducer producer;

    @BeforeEach
    void setUp() {
        mqProperties = new MqProperties();
        matchProperties = new MatchProperties();
        matchProperties.setEngine("striped");
        producer = new DealMessageProducer(rocketMQTemplate, mqProperties, matchProperties, stats);
    }

    @Test
    void asyncBuyAndSellUseTheirUserIdsAsHashKeys() {
        producer.asyncSendOrderlyByUser(context(), true);
        producer.asyncSendOrderlyByUser(context(), false);

        verify(rocketMQTemplate).asyncSendOrderly(eq("STOCKSIM_DEAL_BOOKING:BUY"),
                any(Message.class), eq("101"), any(SendCallback.class));
        verify(rocketMQTemplate).asyncSendOrderly(eq("STOCKSIM_DEAL_BOOKING:SELL"),
                any(Message.class), eq("202"), any(SendCallback.class));
    }

    @Test
    void stripedCompensationUsesSameUserHashAsInitialSend() {
        producer.resendOrderly(context(), true);
        producer.resendOrderly(context(), false);

        verify(rocketMQTemplate).syncSendOrderly(eq("STOCKSIM_DEAL_BOOKING:BUY"),
                any(Message.class), eq("101"));
        verify(rocketMQTemplate).syncSendOrderly(eq("STOCKSIM_DEAL_BOOKING:SELL"),
                any(Message.class), eq("202"));
    }

    @Test
    void legacyCompensationKeepsOrderHash() {
        matchProperties.setEngine("legacy");
        producer.resendOrderly(context(), true);
        producer.resendOrderly(context(), false);

        verify(rocketMQTemplate).syncSendOrderly(eq("STOCKSIM_DEAL_BOOKING:BUY"),
                any(Message.class), eq("B1"));
        verify(rocketMQTemplate).syncSendOrderly(eq("STOCKSIM_DEAL_BOOKING:SELL"),
                any(Message.class), eq("S1"));
    }

    @Test
    void asyncDealUsesStockCodeHashKeyByDefault() {
        producer.asyncSendDeal(context());

        verify(rocketMQTemplate).asyncSendOrderly(eq("STOCKSIM_DEAL_BOOKING:DEAL"),
                any(Message.class), eq("600000"), any(SendCallback.class));
        verify(stats).recordBookingSendStarted(eq("D1"), eq(1), org.mockito.ArgumentMatchers.anyLong());
        verify(stats).recordBookingSendStarted(eq("D1"), eq(2), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void asyncDealSupportsDealNoHashKeyFallback() {
        mqProperties.setDealHashKey("dealNo");
        producer.asyncSendDeal(context());

        verify(rocketMQTemplate).asyncSendOrderly(eq("STOCKSIM_DEAL_BOOKING:DEAL"),
                any(Message.class), eq("D1"), any(SendCallback.class));
    }

    @Test
    void syncDealUsesStockCodeHashKey() {
        producer.syncSendDeal(context());

        verify(rocketMQTemplate).syncSendOrderly(eq("STOCKSIM_DEAL_BOOKING:DEAL"),
                any(Message.class), eq("600000"));
        verify(stats).recordBookingSendFinished(eq("D1"), eq(1), org.mockito.ArgumentMatchers.anyLong());
        verify(stats).recordBookingSendFinished(eq("D1"), eq(2), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void messageCarriesDealKeyAndBookingPayload() {
        producer.asyncSendOrderlyByUser(context(), true);

        ArgumentCaptor<Message<DealBookingMessage>> captor = ArgumentCaptor.forClass(Message.class);
        verify(rocketMQTemplate).asyncSendOrderly(eq("STOCKSIM_DEAL_BOOKING:BUY"),
                captor.capture(), eq("101"), any(SendCallback.class));
        Message<DealBookingMessage> message = captor.getValue();
        assertThat(message.getHeaders().get(RocketMQHeaders.KEYS)).isEqualTo("D1");
        assertThat(message.getPayload().getBuyerUserId()).isEqualTo(101L);
        assertThat(message.getPayload().getDealQty()).isEqualTo(100L);
    }

    private DealContext context() {
        return new DealContext("D1", 1L, "600000", new BigDecimal("9.90"), 100, "B1", "S1", 101L, 202L);
    }
}
