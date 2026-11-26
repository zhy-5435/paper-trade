package com.stocksim.settlement.task;

import com.stocksim.common.properties.ReconcileProperties;
import com.stocksim.settlement.service.ReconcileService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 运行时对账定时任务（OBS-01）：周期性核对资金/持仓/订单三方口径并写 reconcile_diff。
 * 单轮按 user_id 游标轮转 batch-size 个用户；异常不外抛，避免调度线程被单次失败终止。
 */
@Component
public class ReconcileTask {

    private static final Logger log = LoggerFactory.getLogger(ReconcileTask.class);

    private final ReconcileService reconcileService;
    private final ReconcileProperties properties;

    public ReconcileTask(ReconcileService reconcileService, ReconcileProperties properties) {
        this.reconcileService = reconcileService;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${stocksim.reconcile.interval-ms:600000}",
            initialDelayString = "${stocksim.reconcile.initial-delay-ms:300000}")
    public void run() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            reconcileService.reconcileBatch();
        } catch (Exception e) {
            log.error("运行时对账失败，下一轮重试", e);
        }
    }
}