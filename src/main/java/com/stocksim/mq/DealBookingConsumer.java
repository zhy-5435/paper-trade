package com.stocksim.mq;

import com.stocksim.common.properties.BookingBatchProperties;
import com.stocksim.common.properties.MqProperties;
import com.stocksim.match.engine.MatchStats;
import com.stocksim.match.entity.DealBookingTask;
import com.stocksim.match.service.DealBookingMergedService;
import com.stocksim.match.service.DealBookingTaskService;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.spring.annotation.ConsumeMode;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.core.RocketMQPushConsumerLifecycleListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

/**
 * N2 striped 统一成交消费者：tag=DEAL，dealNo 分片顺序消费，一笔成交在一个事务内记买卖双侧。
 * 逐侧幂等（流水存在/任务已记账跳过，待人工跳过），双侧完成直接 ACK；legacy BUY/SELL 消费者保持不变。
 */
@Component
@ConditionalOnExpression("'${stocksim.match.engine:striped}' == 'striped' and '${stocksim.deal.notify:mq}' == 'mq'")
@RocketMQMessageListener(
        topic = "${stocksim.mq.topic}",
        consumerGroup = "${stocksim.mq.deal-consumer-group:stocksim-deal-consumer}",
        selectorExpression = "${stocksim.mq.deal-tag:DEAL}",
        consumeMode = ConsumeMode.ORDERLY)
public class DealBookingConsumer implements RocketMQListener<DealBookingMessage>, RocketMQPushConsumerLifecycleListener {

    private final DealBookingMergedService mergedService;
    private final DealBookingTaskService taskService;
    private final MqTestHooks testHooks;
    private final MqProperties mqProperties;
    private final DealBookingFailureHandler failureHandler;
    private final MatchStats stats;
    private final BookingBatchProperties batchProperties;
    private final BookingBatchExecutor batchExecutor;

    public DealBookingConsumer(DealBookingMergedService mergedService, DealBookingTaskService taskService,
                               MqTestHooks testHooks, MqProperties mqProperties,
                               DealBookingFailureHandler failureHandler, MatchStats stats,
                               BookingBatchProperties batchProperties, BookingBatchExecutor batchExecutor) {
        this.mergedService = mergedService;
        this.taskService = taskService;
        this.testHooks = testHooks;
        this.mqProperties = mqProperties;
        this.failureHandler = failureHandler;
        this.stats = stats;
        this.batchProperties = batchProperties;
        this.batchExecutor = batchExecutor;
    }

    @Override
    public void onMessage(DealBookingMessage message) {
        if (testHooks.isConsumePaused()) {
            testHooks.markConsumePaused();
            throw new IllegalStateException("[test-mode] 统一成交消费暂停, dealNo=" + message.getDealNo());
        }
        if (batchProperties.isEnabled()) {
            // 批次 B：登记首次消费时间（MQ 等收阶段）；入队成功才返回（ACK）；队列满抛出由 MQ 重试
            stats.recordBatchReceived(message.getDealNo());
            if (!batchExecutor.submit(message.toDealContext())) {
                throw new IllegalStateException("本地记账队列已满，等待 MQ 重试, dealNo=" + message.getDealNo());
            }
            return;
        }
        // 同一事务记双侧：同线程按侧登记尝试，提交后两侧分别归集 lag/阶段耗时
        stats.beginBookingAttempt(message.getDealNo(), DealBookingTask.SIDE_BUY);
        stats.beginBookingAttempt(message.getDealNo(), DealBookingTask.SIDE_SELL);
        try {
            mergedService.bookBoth(message.toDealContext());
        } catch (RuntimeException e) {
            boolean buyHandled = taskService.isFailed(message.getDealNo(), true)
                    || failureHandler.handle(message.getDealNo(), true, e);
            boolean sellHandled = taskService.isFailed(message.getDealNo(), false)
                    || failureHandler.handle(message.getDealNo(), false, e);
            if (buyHandled && sellHandled) {
                return; // 确定性失败已转人工，停止重试
            }
            throw e;
        } finally {
            stats.finishBookingAttempt();
        }
    }

    @Override
    public void prepareStart(DefaultMQPushConsumer consumer) {
        consumer.setMaxReconsumeTimes(mqProperties.getMaxReconsumeTimes());
        consumer.setConsumeThreadMin(mqProperties.getDealConsumeThreadMin());
        consumer.setConsumeThreadMax(mqProperties.getDealConsumeThreadMax());
        if (mqProperties.isTestMode()) {
            consumer.setSuspendCurrentQueueTimeMillis(3000);
        }
    }
}
