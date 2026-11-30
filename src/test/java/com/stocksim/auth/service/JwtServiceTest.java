package com.stocksim.auth.service;

import com.stocksim.auth.properties.JwtProperties;
import com.stocksim.common.context.UserContext.LoginUser;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private JwtService serviceWithExpireHours(long hours) {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("unit-test-secret-unit-test-secret-123456");
        properties.setExpireHours(hours);
        return new JwtService(properties);
    }

    @Test
    void generateAndParseRoundTrip() {
        JwtService service = serviceWithExpireHours(24);
        String token = service.generate(42L, "user01", 1);
        LoginUser user = service.parse(token);
        assertThat(user.userId()).isEqualTo(42L);
        assertThat(user.username()).isEqualTo("user01");
        assertThat(user.role()).isEqualTo(1);
    }

    @Test
    void expiredTokenRejected() {
        JwtService service = serviceWithExpireHours(-1);
        String token = service.generate(42L, "user01", 1);
        assertThatThrownBy(() -> service.parse(token)).isInstanceOf(ExpiredJwtException.class);
    }

    @Test
    void tamperedTokenRejected() {
        JwtService service = serviceWithExpireHours(24);
        String token = service.generate(42L, "user01", 1);
        // 改签名尾字符可能只动到 base64 填充位导致签名解码不变，改中段字符确保篡改生效
        int index = token.length() / 2;
        char original = token.charAt(index);
        char replacement = original == 'A' ? 'B' : 'A';
        String tampered = token.substring(0, index) + replacement + token.substring(index + 1);
        assertThatThrownBy(() -> service.parse(tampered)).isInstanceOf(JwtException.class);
    }

    @Test
    void garbageTokenRejected() {
        JwtService service = serviceWithExpireHours(24);
        assertThatThrownBy(() -> service.parse("not-a-jwt")).isInstanceOf(JwtException.class);
    }

    @Test
    void tokenSignedWithDifferentSecretRejected() {
        String token = serviceWithExpireHours(24).generate(42L, "user01", 1);
        JwtProperties otherProps = new JwtProperties();
        otherProps.setSecret("another-secret-another-secret-123456789");
        otherProps.setExpireHours(24);
        JwtService otherService = new JwtService(otherProps);
        assertThatThrownBy(() -> otherService.parse(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void missingSecretRejectedAtStartup() {
        assertThatThrownBy(() -> new JwtService(new JwtProperties()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未配置");
    }

    @Test
    void blankSecretRejectedAtStartup() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("   ");
        assertThatThrownBy(() -> new JwtService(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未配置");
    }

    @Test
    void publicDefaultSecretRejectedAtStartup() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("change-me-at-least-32-bytes-long-secret");
        assertThatThrownBy(() -> new JwtService(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("公开默认值");
    }

    @Test
    void shortSecretRejectedAtStartup() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("too-short-secret");
        assertThatThrownBy(() -> new JwtService(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不足 32 字节");
    }
}