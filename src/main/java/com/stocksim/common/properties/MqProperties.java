package com.stocksim.common.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "stocksim.mq")
public class MqProperties {

    private String topic = "STOCKSIM_DEAL_BOOKING";
    private String buyTag = "BUY";
    private String sellTag = "SELL";
    private String dealTag = "DEAL";
    private String buyConsumerGroup = "stocksim-buy-consumer";
    private String sellConsumerGroup = "stocksim-sell-consumer";
    private String dealConsumerGroup = "stocksim-deal-consumer";
    /** 统一 DEAL 消息分区键：stockCode（批次 B，同股票顺序）或 dealNo（逐成交） */
    private String dealHashKey = "stockCode";
    private int maxReconsumeTimes = 5;
    private int dealConsumeThreadMin = 16;
    private int dealConsumeThreadMax = 32;
    private int compensateBatchSize = 200;
    private boolean testMode = false;

    public String getTopic() {
        return topic;
    }

    public void setTopic(String topic) {
        this.topic = topic;
    }

    public String getBuyTag() {
        return buyTag;
    }

    public void setBuyTag(String buyTag) {
        this.buyTag = buyTag;
    }

    public String getSellTag() {
        return sellTag;
    }

    public void setSellTag(String sellTag) {
        this.sellTag = sellTag;
    }

    public String getDealTag() {
        return dealTag;
    }

    public void setDealTag(String dealTag) {
        this.dealTag = dealTag;
    }

    public String getBuyConsumerGroup() {
        return buyConsumerGroup;
    }

    public void setBuyConsumerGroup(String buyConsumerGroup) {
        this.buyConsumerGroup = buyConsumerGroup;
    }

    public String getSellConsumerGroup() {
        return sellConsumerGroup;
    }

    public void setSellConsumerGroup(String sellConsumerGroup) {
        this.sellConsumerGroup = sellConsumerGroup;
    }

    public String getDealConsumerGroup() {
        return dealConsumerGroup;
    }

    public void setDealConsumerGroup(String dealConsumerGroup) {
        this.dealConsumerGroup = dealConsumerGroup;
    }

    public String getDealHashKey() {
        return dealHashKey;
    }

    public void setDealHashKey(String dealHashKey) {
        this.dealHashKey = dealHashKey;
    }

    public int getMaxReconsumeTimes() {
        return maxReconsumeTimes;
    }

    public void setMaxReconsumeTimes(int maxReconsumeTimes) {
        this.maxReconsumeTimes = maxReconsumeTimes;
    }

    public int getDealConsumeThreadMin() {
        return dealConsumeThreadMin;
    }

    public void setDealConsumeThreadMin(int dealConsumeThreadMin) {
        this.dealConsumeThreadMin = dealConsumeThreadMin;
    }

    public int getDealConsumeThreadMax() {
        return dealConsumeThreadMax;
    }

    public void setDealConsumeThreadMax(int dealConsumeThreadMax) {
        this.dealConsumeThreadMax = dealConsumeThreadMax;
    }

    public int getCompensateBatchSize() {
        return compensateBatchSize;
    }

    public void setCompensateBatchSize(int compensateBatchSize) {
        this.compensateBatchSize = compensateBatchSize;
    }

    public boolean isTestMode() {
        return testMode;
    }

    public void setTestMode(boolean testMode) {
        this.testMode = testMode;
    }
}