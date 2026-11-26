package com.stocksim.common.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "stocksim.reconcile")
public class ReconcileProperties {

    /** 运行时对账开关（OBS-01）：默认开启，周期由 interval-ms 控制 */
    private boolean enabled = true;
    /** 单轮核对的用户数上限（按 user_id 游标轮转，全量用户分多轮覆盖） */
    private int batchSize = 200;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
    }
}