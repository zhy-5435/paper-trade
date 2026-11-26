package com.stocksim.common.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "stocksim.alarm")
public class AlarmProperties {

    /** 告警外发 webhook（OBS-01）：为空只打日志；配置后死信/对账差异 POST JSON 到该地址 */
    private String webhookUrl = "";

    public String getWebhookUrl() {
        return webhookUrl;
    }

    public void setWebhookUrl(String webhookUrl) {
        this.webhookUrl = webhookUrl;
    }
}