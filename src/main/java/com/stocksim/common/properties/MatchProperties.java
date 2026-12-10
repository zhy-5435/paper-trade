package com.stocksim.common.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "stocksim.match")
public class MatchProperties {

    private String engine = "striped";
    private int stripes = Math.min(4, Runtime.getRuntime().availableProcessors());
    private int queueCapacity = 10000;
    private long sweeperIntervalMs = 1000;
    private int sweeperBatchSize = 500;
    private Journal journal = new Journal();
    private boolean testMode = false;

    public String getEngine() {
        return engine;
    }

    public void setEngine(String engine) {
        if (!"legacy".equals(engine) && !"striped".equals(engine)) {
            throw new IllegalArgumentException("stocksim.match.engine 仅支持 legacy|striped");
        }
        this.engine = engine;
    }

    public int getStripes() {
        return stripes;
    }

    public void setStripes(int stripes) {
        if (stripes < 1) {
            throw new IllegalArgumentException("stocksim.match.stripes 必须大于 0");
        }
        this.stripes = stripes;
    }

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(int queueCapacity) {
        if (queueCapacity < 1) {
            throw new IllegalArgumentException("stocksim.match.queue-capacity 必须大于 0");
        }
        this.queueCapacity = queueCapacity;
    }

    public long getSweeperIntervalMs() {
        return sweeperIntervalMs;
    }

    public void setSweeperIntervalMs(long sweeperIntervalMs) {
        if (sweeperIntervalMs < 1) {
            throw new IllegalArgumentException("stocksim.match.sweeper-interval-ms 必须大于 0");
        }
        this.sweeperIntervalMs = sweeperIntervalMs;
    }

    public int getSweeperBatchSize() {
        return sweeperBatchSize;
    }

    public void setSweeperBatchSize(int sweeperBatchSize) {
        if (sweeperBatchSize < 1) {
            throw new IllegalArgumentException("stocksim.match.sweeper-batch-size 必须大于 0");
        }
        this.sweeperBatchSize = sweeperBatchSize;
    }

    public Journal getJournal() {
        return journal;
    }

    public void setJournal(Journal journal) {
        this.journal = journal;
    }

    public boolean isTestMode() {
        return testMode;
    }

    public void setTestMode(boolean testMode) {
        this.testMode = testMode;
    }

    public static class Journal {

        private int batchSize = 64;
        private long lingerMs = 2;
        private int queueCapacity = 4096;
        private int retry = 1;

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            if (batchSize < 1) {
                throw new IllegalArgumentException("stocksim.match.journal.batch-size 必须大于 0");
            }
            this.batchSize = batchSize;
        }

        public long getLingerMs() {
            return lingerMs;
        }

        public void setLingerMs(long lingerMs) {
            if (lingerMs < 0) {
                throw new IllegalArgumentException("stocksim.match.journal.linger-ms 不能小于 0");
            }
            this.lingerMs = lingerMs;
        }

        public int getQueueCapacity() {
            return queueCapacity;
        }

        public void setQueueCapacity(int queueCapacity) {
            if (queueCapacity < 1) {
                throw new IllegalArgumentException("stocksim.match.journal.queue-capacity 必须大于 0");
            }
            this.queueCapacity = queueCapacity;
        }

        public int getRetry() {
            return retry;
        }

        public void setRetry(int retry) {
            if (retry < 0) {
                throw new IllegalArgumentException("stocksim.match.journal.retry 不能小于 0");
            }
            this.retry = retry;
        }
    }
}
