package com.stocksim.common.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 批次 A 减量开关：Java 字段默认 false，标准 application.yml 自 G3 验证后显式置 true；最终生效值以启动日志 perf-effective-config 为准。 */
@ConfigurationProperties(prefix = "stocksim.perf")
public class PerfProperties {

    private boolean journalBatchOpenLock = false;
    private boolean mergedAccountSettlement = false;

    public boolean isJournalBatchOpenLock() {
        return journalBatchOpenLock;
    }

    public void setJournalBatchOpenLock(boolean journalBatchOpenLock) {
        this.journalBatchOpenLock = journalBatchOpenLock;
    }

    public boolean isMergedAccountSettlement() {
        return mergedAccountSettlement;
    }

    public void setMergedAccountSettlement(boolean mergedAccountSettlement) {
        this.mergedAccountSettlement = mergedAccountSettlement;
    }
}
