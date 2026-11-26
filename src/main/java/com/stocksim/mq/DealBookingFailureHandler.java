package com.stocksim.mq;

import com.stocksim.match.service.DealBookingTaskService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 记账消费失败处理（FUN-02）：确定性失败（CHECK 约束等，重试必然复现）记录原因后转人工并 ACK，
 * 不再做无意义重发；其余异常计入尝试次数并继续抛出让 MQ 重投。
 */
@Component
@ConditionalOnProperty(prefix = "stocksim.deal", name = "notify", havingValue = "mq", matchIfMissing = true)
public class DealBookingFailureHandler {

    private static final Logger log = LoggerFactory.getLogger(DealBookingFailureHandler.class);

    private final DealBookingTaskService taskService;

    public DealBookingFailureHandler(DealBookingTaskService taskService) {
        this.taskService = taskService;
    }

    /**
     * @return true 表示已转人工等待处理，消息应 ACK（不再重试）；false 表示可重试，调用方应继续抛出
     */
    public boolean handle(String dealNo, boolean buy, RuntimeException e) {
        String sideName = buy ? "买方" : "卖方";
        if (DealBookingTaskService.isDeterministicFailure(e)) {
            markQuietly(() -> taskService.markFailed(dealNo, buy, String.valueOf(e)), dealNo);
            log.error("[记账告警] {}确定性记账失败，已停止自动重试转人工, dealNo={}", sideName, dealNo, e);
            return true;
        }
        markQuietly(() -> taskService.markFailure(dealNo, buy, String.valueOf(e)), dealNo);
        return false;
    }

    private void markQuietly(Runnable action, String dealNo) {
        try {
            action.run();
        } catch (Exception ex) {
            // 状态记录失败不能掩盖原始记账异常：仅告警，由调用方决定重试/ACK
            log.error("记账任务状态更新失败, dealNo={}", dealNo, ex);
        }
    }
}