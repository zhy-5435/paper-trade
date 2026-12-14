package com.stocksim.common.config;

import com.stocksim.common.properties.AcceptGroupCommitProperties;
import com.stocksim.common.properties.BookingBatchProperties;
import com.stocksim.common.properties.MatchProperties;
import com.stocksim.common.properties.MqProperties;
import com.stocksim.common.properties.PerfProperties;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.Arrays;

/**
 * G3 诊断修正：启动完成后打印性能相关配置的最终生效值（YAML/profile/环境变量覆盖后的结果），
 * 避免用 @ConfigurationProperties 的 Java 字段默认值推断运行行为（G2 曾因此误判微批已开启）。
 */
@Component
public class PerfEffectiveConfigLogger {

    private static final Logger log = LoggerFactory.getLogger(PerfEffectiveConfigLogger.class);

    private final PerfProperties perf;
    private final BookingBatchProperties bookingBatch;
    private final MatchProperties match;
    private final MqProperties mq;
    private final DataSource dataSource;
    private final Environment environment;
    private final AcceptGroupCommitProperties acceptGroupCommit;
    private final long compensateIntervalMs;

    public PerfEffectiveConfigLogger(PerfProperties perf, BookingBatchProperties bookingBatch,
                                     MatchProperties match, MqProperties mq, DataSource dataSource,
                                     Environment environment, AcceptGroupCommitProperties acceptGroupCommit,
                                     @Value("${stocksim.mq.compensate-interval-ms:5000}") long compensateIntervalMs) {
        this.perf = perf;
        this.bookingBatch = bookingBatch;
        this.match = match;
        this.mq = mq;
        this.dataSource = dataSource;
        this.environment = environment;
        this.acceptGroupCommit = acceptGroupCommit;
        this.compensateIntervalMs = compensateIntervalMs;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void logEffectiveConfig() {
        String hikari = "n/a";
        if (dataSource instanceof HikariDataSource hikariDs) {
            hikari = String.format("autoCommit=%s, maxPool=%d, minIdle=%d, jdbcUrl=%s",
                    hikariDs.isAutoCommit(), hikariDs.getMaximumPoolSize(),
                    hikariDs.getMinimumIdle(), hikariDs.getJdbcUrl());
        }
        log.info("[perf-effective-config] profiles={}; A1.journalBatchOpenLock={}; A2.mergedAccountSettlement={}; "
                        + "B.bookingBatch.enabled={} (maxSize={}, maxWaitMs={}, queueCapacity={}, retryAttempts={}); "
                        + "match.engine={} (stripes={}, journal.batchSize={}, journal.lingerMs={}); "
                        + "mq.dealHashKey={}, mq.topic={}, mq.dealConsumerGroup={}, mq.compensateIntervalMs={}, mq.compensateBatchSize={}; "
                        + "H2.acceptGroupCommit={} (maxSize={}, maxWaitMs={}, queueCapacity={}, responseTimeoutMs={}); "
                        + "hikari: {}",
                Arrays.toString(environment.getActiveProfiles()),
                perf.isJournalBatchOpenLock(), perf.isMergedAccountSettlement(),
                bookingBatch.isEnabled(), bookingBatch.getMaxSize(), bookingBatch.getMaxWaitMs(),
                bookingBatch.getQueueCapacity(), bookingBatch.getRetryAttempts(),
                match.getEngine(), match.getStripes(), match.getJournal().getBatchSize(), match.getJournal().getLingerMs(),
                mq.getDealHashKey(), mq.getTopic(), mq.getDealConsumerGroup(), compensateIntervalMs, mq.getCompensateBatchSize(),
                acceptGroupCommit.isEnabled(), acceptGroupCommit.getMaxSize(), acceptGroupCommit.getMaxWaitMs(),
                acceptGroupCommit.getQueueCapacity(), acceptGroupCommit.getResponseTimeoutMs(),
                hikari);
    }
}