package com.stocksim.common.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 性能减量开关：标准 application.yml 默认启用；最终生效值以启动日志 perf-effective-config 为准。 */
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
