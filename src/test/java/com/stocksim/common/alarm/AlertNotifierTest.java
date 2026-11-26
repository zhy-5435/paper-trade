package com.stocksim.common.alarm;

import com.stocksim.common.properties.AlarmProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AlertNotifierTest {

    private static final String HOOK = "http://localhost:9999/alert";

    @Test
    void 配置webhook时POST标题与详情() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        AlarmProperties properties = new AlarmProperties();
        properties.setWebhookUrl(HOOK);
        AlertNotifier notifier = new AlertNotifier(properties, builder.build());

        server.expect(requestTo(HOOK))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(containsString("\"title\":\"运行时对账差异\"")))
                .andExpect(content().string(containsString("\"detail\":\"diffs=1\"")))
                .andRespond(withSuccess());
        notifier.send("运行时对账差异", "diffs=1");

        server.verify();
    }

    @Test
    void 未配置webhook只记日志不外发() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        AlertNotifier notifier = new AlertNotifier(new AlarmProperties(), builder.build());

        assertThatCode(() -> notifier.send("t", "d")).doesNotThrowAnyException();
        server.verify();
    }

    @Test
    void 外发失败不外抛() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        AlarmProperties properties = new AlarmProperties();
        properties.setWebhookUrl(HOOK);
        AlertNotifier notifier = new AlertNotifier(properties, builder.build());

        server.expect(requestTo(HOOK)).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertThatCode(() -> notifier.send("t", "d")).doesNotThrowAnyException();
        server.verify();
    }
}