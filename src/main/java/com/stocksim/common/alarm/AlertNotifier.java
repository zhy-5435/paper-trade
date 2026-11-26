package com.stocksim.common.alarm;

import com.stocksim.common.properties.AlarmProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 告警外发（OBS-01）：死信、对账差异等需要人工介入的事件统一走这里。
 * 未配置 stocksim.alarm.webhook-url 时只记录日志；外发失败仅告警，不影响主流程。
 */
@Component
public class AlertNotifier {

    private static final Logger log = LoggerFactory.getLogger(AlertNotifier.class);

    private final String webhookUrl;
    private final RestClient restClient;

    // 两个构造器（测试注入 RestClient 用包级私有），Spring 必须显式指定注入入口
    @Autowired
    public AlertNotifier(AlarmProperties properties, RestClient.Builder builder) {
        this(properties, isConfigured(properties.getWebhookUrl()) ? buildClient(builder) : null);
    }

    AlertNotifier(AlarmProperties properties, RestClient restClient) {
        this.webhookUrl = properties.getWebhookUrl();
        this.restClient = isConfigured(webhookUrl) ? restClient : null;
    }

    private static boolean isConfigured(String webhookUrl) {
        return webhookUrl != null && !webhookUrl.isBlank();
    }

    private static RestClient buildClient(RestClient.Builder builder) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(2000);
        return builder.requestFactory(factory).build();
    }

    public void send(String title, String detail) {
        if (restClient == null) {
            log.debug("未配置告警 webhook，仅记录日志: {} - {}", title, detail);
            return;
        }
        try {
            restClient.post()
                    .uri(webhookUrl)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("title", title, "detail", detail,
                            "timestamp", LocalDateTime.now().toString()))
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.warn("告警外发失败（不影响主流程）: {} - {}", title, detail, e);
        }
    }
}