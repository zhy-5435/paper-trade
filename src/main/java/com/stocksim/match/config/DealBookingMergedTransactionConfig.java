package com.stocksim.match.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * N2 合并记账事务：外层一笔成交一个事务，买卖两侧各用 NESTED 保存点隔离，
 * 单侧确定性失败只回滚该侧、继续健康侧；非确定性异常整体回滚由 MQ 重试。
 */
@Configuration
@ConditionalOnProperty(prefix = "stocksim.match", name = "engine", havingValue = "striped", matchIfMissing = true)
public class DealBookingMergedTransactionConfig {

    @Bean
    public TransactionTemplate dealBookingMergedTransactionTemplate(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        return template;
    }

    /** 批次 B：一个股票微批一个外层事务，批量 SQL 在提交前一次落库 */
    @Bean
    public TransactionTemplate dealBookingBatchTransactionTemplate(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        return template;
    }

    @Bean
    public TransactionTemplate dealBookingSideTransactionTemplate(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return template;
    }
}
