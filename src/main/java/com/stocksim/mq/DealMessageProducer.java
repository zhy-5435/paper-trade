package com.stocksim.mq;

import com.stocksim.common.properties.MatchProperties;
import com.stocksim.common.properties.MqProperties;
import com.stocksim.match.engine.DealContext;
import com.stocksim.match.engine.MatchStats;
import com.stocksim.match.entity.DealBookingTask;
import org.apache.rocketmq.client.producer.SendCallback;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.TransactionSendResult;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.RocketMQHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;

/**
 * 成交记账消息生产者（R2规划 Q4/Q7）。
 * BUY/SELL 走事务消息（半消息 → 本地执行器 → COMMIT/ROLLBACK → 回查），keys=dealNo。
 * 注：RocketMQ 事务消息不支持 MessageQueueSelector（客户端 sendMessageInTransaction 走轮询选队列），
 * 故同订单顺序性由消费端 ORDERLY + 幂等前置 + 版本 CAS 保证；补偿补发为普通消息，用 order_no 分片键顺序发送。
 */
@Component
@ConditionalOnProperty(prefix = "stocksim.deal", name = "notify", havingValue = "mq", matchIfMissing = true)
public class DealMessageProducer {

    private static final Logger log = LoggerFactory.getLogger(DealMessageProducer.class);

    private final RocketMQTemplate rocketMQTemplate;
    private final MqProperties mqProperties;
    private final MatchProperties matchProperties;
    private final MatchStats stats;

    public DealMessageProducer(RocketMQTemplate rocketMQTemplate, MqProperties mqProperties,
                                MatchProperties matchProperties, MatchStats stats) {
        this.rocketMQTemplate = rocketMQTemplate;
        this.mqProperties = mqProperties;
        this.matchProperties = matchProperties;
        this.stats = stats;
    }

    public TransactionSendResult sendBuy(DealContext ctx) {
        return sendTransaction(ctx, mqProperties.getBuyTag());
    }

    public TransactionSendResult sendSell(DealContext ctx) {
        return sendTransaction(ctx, mqProperties.getSellTag());
    }

    private TransactionSendResult sendTransaction(DealContext ctx, String tag) {
        String destination = mqProperties.getTopic() + ":" + tag;
        Message<DealBookingMessage> message = MessageBuilder.withPayload(DealBookingMessage.from(ctx))
                .setHeader(RocketMQHeaders.KEYS, ctx.dealNo())
                .build();
        // arg=ctx 仅本地执行器使用（同 JVM，不序列化）
        return rocketMQTemplate.sendMessageInTransaction(destination, message, ctx);
    }

    /** M3：成交事实提交后异步顺序发送，按用户串行；发送失败由记账任务补偿兜底 */
    public void asyncSendOrderlyByUser(DealContext ctx, boolean buy) {
        String tag = buy ? mqProperties.getBuyTag() : mqProperties.getSellTag();
        String destination = mqProperties.getTopic() + ":" + tag;
        Long userId = buy ? ctx.buyerUserId() : ctx.sellerUserId();
        String hashKey = String.valueOf(userId);
        Message<DealBookingMessage> message = MessageBuilder.withPayload(DealBookingMessage.from(ctx))
                .setHeader(RocketMQHeaders.KEYS, ctx.dealNo())
                .build();
        int side = buy ? DealBookingTask.SIDE_BUY : DealBookingTask.SIDE_SELL;
        long sendStarted = System.nanoTime();
        stats.recordBookingSendStarted(ctx.dealNo(), side, sendStarted);
        try {
            rocketMQTemplate.asyncSendOrderly(destination, message, hashKey, new SendCallback() {
                @Override
                public void onSuccess(SendResult sendResult) {
                    log.debug("成交通知发送成功, dealNo={}, side={}", ctx.dealNo(), buy ? "BUY" : "SELL");
                }

                @Override
                public void onException(Throwable e) {
                    stats.bookingSendFailed();
                    log.warn("成交通知发送失败(F2)，记账任务补偿兜底, dealNo={}, side={}",
                            ctx.dealNo(), buy ? "BUY" : "SELL", e);
                }
            });
        } finally {
            stats.recordBookingSendFinished(ctx.dealNo(), side, sendStarted);
        }
    }

    /** 批次 B：统一 DEAL 消息分区键，默认按 stockCode 保证同股票顺序；回退前必须排空旧消息 */
    private String dealHashKey(DealContext ctx) {
        return "dealNo".equalsIgnoreCase(mqProperties.getDealHashKey()) ? ctx.dealNo() : ctx.stockCode();
    }

    /** N2：striped 统一成交消息，一笔成交只发一条，双侧在同一消费事务内记账 */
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
                    log.debug("统一成交通知发送成功, dealNo={}", ctx.dealNo());
                }

                @Override
                public void onException(Throwable e) {
                    stats.bookingSendFailed();
                    log.warn("统一成交通知发送失败(F2)，记账任务补偿兜底, dealNo={}", ctx.dealNo(), e);
                }
            });
        } finally {
            stats.recordBookingSendFinished(ctx.dealNo(), DealBookingTask.SIDE_BUY, sendStarted);
            stats.recordBookingSendFinished(ctx.dealNo(), DealBookingTask.SIDE_SELL, sendStarted);
        }
    }

    /** N2：striped 补偿/人工重试统一成交消息（普通顺序消息，dealNo 分片） */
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

    /** 补偿补发（Q7）：striped 按用户串行，legacy 按订单串行；消费幂等兜底 */
    public void resendOrderly(DealContext ctx, boolean buy) {
        String tag = buy ? mqProperties.getBuyTag() : mqProperties.getSellTag();
        String destination = mqProperties.getTopic() + ":" + tag;
        String hashKey = "striped".equals(matchProperties.getEngine())
                ? String.valueOf(buy ? ctx.buyerUserId() : ctx.sellerUserId())
                : buy ? ctx.buyerOrderNo() : ctx.sellerOrderNo();
        Message<DealBookingMessage> message = MessageBuilder.withPayload(DealBookingMessage.from(ctx))
                .setHeader(RocketMQHeaders.KEYS, ctx.dealNo())
                .build();
        int side = buy ? DealBookingTask.SIDE_BUY : DealBookingTask.SIDE_SELL;
        long sendStarted = System.nanoTime();
        stats.recordBookingSendStarted(ctx.dealNo(), side, sendStarted);
        try {
            rocketMQTemplate.syncSendOrderly(destination, message, hashKey);
        } finally {
            stats.recordBookingSendFinished(ctx.dealNo(), side, sendStarted);
        }
    }
}