package com.stocksim.mq;

import com.stocksim.common.alarm.AlertNotifier;
import com.stocksim.match.service.DealBookingTaskService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.function.BooleanSupplier;

/**
 * 记账消费失败处理（FUN-02）：确定性失败（CHECK 约束等，重试必然复现）记录原因后转人工并 ACK，
 * 不再做无意义重发；其余异常计入尝试次数并继续抛出让 MQ 重投。
 */
@Component
public class DealBookingFailureHandler {

    private static final Logger log = LoggerFactory.getLogger(DealBookingFailureHandler.class);

    private final DealBookingTaskService taskService;
    private final AlertNotifier alertNotifier;

    public DealBookingFailureHandler(DealBookingTaskService taskService, AlertNotifier alertNotifier) {
        this.taskService = taskService;
        this.alertNotifier = alertNotifier;
    }

    /**
     * @return true 表示已转人工等待处理，消息应 ACK（不再重试）；false 表示可重试，调用方应继续抛出
     */
    public boolean handle(String dealNo, boolean buy, RuntimeException e) {
        String sideName = buy ? "买方" : "卖方";
        if (DealBookingTaskService.isDeterministicFailure(e)) {
            boolean marked = markQuietly(() -> taskService.markFailed(dealNo, buy, String.valueOf(e)), dealNo);
            if (!marked && taskService.isBooked(dealNo, buy)) {
                log.debug("记账重复投递，本侧已成功, dealNo={}, side={}", dealNo, sideName);
                return true;
            }
            return alertDeterministicFailure(dealNo, sideName, e, marked);
        }
        markQuietly(() -> {
            taskService.markFailure(dealNo, buy, String.valueOf(e));
            return true;
        }, dealNo);
        return false;
    }

    /** 同步记账已用保存点回滚失败侧，任务行仍在当前事务可见 */
    public boolean handleInCurrentTransaction(String dealNo, boolean buy, RuntimeException e) {
        if (!DealBookingTaskService.isDeterministicFailure(e)) {
            return false;
        }
        String sideName = buy ? "买方" : "卖方";
        boolean marked = markQuietly(() -> taskService.markFailedInCurrentTransaction(
                dealNo, buy, String.valueOf(e)), dealNo);
        return alertDeterministicFailure(dealNo, sideName, e, marked);
    }

    private boolean alertDeterministicFailure(String dealNo, String sideName, RuntimeException e, boolean marked) {
        String detail = sideName + "确定性记账失败，dealNo=" + dealNo + ", error=" + e.getMessage();
        alertNotifier.send("成交记账确定性失败（" + sideName + "）", detail);
        if (!marked) {
            log.error("[记账告警] 确定性失败转人工状态更新失败，消息仍需重试, dealNo={}", dealNo, e);
            return false;
        }
        log.error("[记账告警] {}确定性记账失败，已停止自动重试转人工, dealNo={}", sideName, dealNo, e);
        return true;
    }

    private boolean markQuietly(BooleanSupplier action, String dealNo) {
        try {
            return action.getAsBoolean();
        } catch (Exception ex) {
            // 状态记录失败不能掩盖原始记账异常：仅告警，由调用方决定重试/ACK
            log.error("记账任务状态更新失败, dealNo={}", dealNo, ex);
            return false;
        }
    }
}