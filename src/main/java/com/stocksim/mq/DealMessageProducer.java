package com.stocksim.mq;

import com.stocksim.common.properties.MqProperties;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.engine.MatchStats;
import com.stocksim.match.entity.DealBookingTask;
import org.apache.rocketmq.client.producer.SendCallback;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.RocketMQHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;

/**
 * 成交记账消息生产者：统一 DEAL 消息，默认按 stockCode 顺序分区（stocksim.mq.deal-hash-key=dealNo 可调整），
 * keys=dealNo；补偿/人工重试发送普通顺序消息。
 */
@Component
public class DealMessageProducer {

    private static final Logger log = LoggerFactory.getLogger(DealMessageProducer.class);

    private final RocketMQTemplate rocketMQTemplate;
    private final MqProperties mqProperties;
    private final MatchStats stats;

    public DealMessageProducer(RocketMQTemplate rocketMQTemplate, MqProperties mqProperties, MatchStats stats) {
        this.rocketMQTemplate = rocketMQTemplate;
        this.mqProperties = mqProperties;
        this.stats = stats;
    }

    private String dealHashKey(DealContext ctx) {
        return "dealNo".equalsIgnoreCase(mqProperties.getDealHashKey()) ? ctx.dealNo() : ctx.stockCode();
    }

    public void asyncSendDeal(DealContext ctx) {
        String destination = mqProperties.getTopic() + ":" + mqProperties.getDealTag();
        Message<DealBookingMessage> message = MessageBuilder.withPayload(DealBookingMessage.from(ctx))
                .setHeader(RocketMQHeaders.KEYS, ctx.dealNo())
                .build();
        long sendStarted = System.nanoTime();
        stats.recordBookingSendStarted(ctx.dealNo(), DealBookingTask.SIDE_BUY, sendStarted);
        stats.recordBookingSendStarted(ctx.dealNo(), DealBookingTask.SIDE_SELL, sendStarted);
        try {
            rocketMQTemplate.asyncSendOrderly(destination, message, dealHashKey(ctx), new SendCallback() {
                @Override
                public void onSuccess(SendResult sendResult) {
                    recordDealSendFinished(ctx.dealNo(), sendStarted);
                    log.debug("统一成交通知发送成功, dealNo={}", ctx.dealNo());
                }

                @Override
                public void onException(Throwable e) {
                    recordDealSendFinished(ctx.dealNo(), sendStarted);
                    stats.bookingSendFailed();
                    log.warn("统一成交通知发送失败，记账任务补偿兜底, dealNo={}", ctx.dealNo(), e);
                }
            });
        } catch (RuntimeException e) {
            recordDealSendFinished(ctx.dealNo(), sendStarted);
            stats.bookingSendFailed();
            throw e;
        }
    }

    private void recordDealSendFinished(String dealNo, long sendStarted) {
        stats.recordBookingSendFinished(dealNo, DealBookingTask.SIDE_BUY, sendStarted);
        stats.recordBookingSendFinished(dealNo, DealBookingTask.SIDE_SELL, sendStarted);
    }

    public void syncSendDeal(DealContext ctx) {
        String destination = mqProperties.getTopic() + ":" + mqProperties.getDealTag();
        Message<DealBookingMessage> message = MessageBuilder.withPayload(DealBookingMessage.from(ctx))
                .setHeader(RocketMQHeaders.KEYS, ctx.dealNo())
                .build();
        long sendStarted = System.nanoTime();
        stats.recordBookingSendStarted(ctx.dealNo(), DealBookingTask.SIDE_BUY, sendStarted);
        stats.recordBookingSendStarted(ctx.dealNo(), DealBookingTask.SIDE_SELL, sendStarted);
        try {
            rocketMQTemplate.syncSendOrderly(destination, message, dealHashKey(ctx));
        } catch (RuntimeException e) {
            stats.bookingSendFailed();
            throw e;
        } finally {
            stats.recordBookingSendFinished(ctx.dealNo(), DealBookingTask.SIDE_BUY, sendStarted);
            stats.recordBookingSendFinished(ctx.dealNo(), DealBookingTask.SIDE_SELL, sendStarted);
        }
    }
}
