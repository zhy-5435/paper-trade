package com.stocksim.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stocksim.common.alarm.AlertNotifier;
import com.stocksim.match.service.DealBookingTaskService;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 买方死信告警消费者（R2规划 Q7 / FUN-02）：订阅 %DLQ%stocksim-buy-consumer，重试耗尽的买消息落死信 →
 * 记账任务置 3 待人工 + 告警（日志 + 可配 webhook，OBS-01）。用 String 载荷保证告警永不因反序列化失败而再入死信。
 */
@Component
@ConditionalOnProperty(prefix = "stocksim.deal", name = "notify", havingValue = "mq", matchIfMissing = true)
@RocketMQMessageListener(
        topic = "%DLQ%${stocksim.mq.buy-consumer-group}",
        consumerGroup = "stocksim-buy-dlq-alarm")
public class BuyDlqAlarmConsumer implements RocketMQListener<String> {

    private static final Logger log = LoggerFactory.getLogger(BuyDlqAlarmConsumer.class);

    private final ObjectMapper objectMapper;
    private final DealBookingTaskService taskService;
    private final AlertNotifier alertNotifier;

    public BuyDlqAlarmConsumer(ObjectMapper objectMapper, DealBookingTaskService taskService,
                               AlertNotifier alertNotifier) {
        this.objectMapper = objectMapper;
        this.taskService = taskService;
        this.alertNotifier = alertNotifier;
    }

    @Override
    public void onMessage(String body) {
        boolean marked = false;
        try {
            DealBookingMessage message = objectMapper.readValue(body, DealBookingMessage.class);
            if (message.getDealNo() != null) {
                marked = taskService.markFailed(message.getDealNo(), true, "消费重试耗尽进入死信");
            }
        } catch (Exception e) {
            log.warn("买方死信告警解析失败，仅记录日志, body={}", body, e);
        }
        if (marked) {
            log.error("[死信告警] 买方记账重试耗尽进入死信, 已置待人工, 需核查/补记, body={}", body);
        } else {
            log.error("[死信告警] 买方记账重试耗尽进入死信, 未能置待人工, 需人工核查/补记, body={}", body);
        }
        alertNotifier.send("成交记账死信（买方）", body);
    }
}