package com.stocksim.auth.service;

import com.stocksim.auth.properties.JwtProperties;
import com.stocksim.common.context.UserContext.LoginUser;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

@Component
public class JwtService {

    private static final String PUBLIC_DEFAULT_SECRET = "change-me-at-least-32-bytes-long-secret";

    private final SecretKey key;
    private final long expireMillis;

    public JwtService(JwtProperties properties) {
        String secret = properties.getSecret();
        if (secret == null || secret.isBlank() || PUBLIC_DEFAULT_SECRET.equals(secret)) {
            throw new IllegalStateException(
                    "stocksim.jwt.secret 未配置或仍为公开默认值，请通过 JWT_SECRET 环境变量或 application-local.yml 配置专属密钥");
        }
        byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (secretBytes.length < 32) {
            throw new IllegalStateException(
                    "stocksim.jwt.secret 不足 32 字节（当前 " + secretBytes.length + "），不满足 HS256 强度要求");
        }
        this.key = Keys.hmacShaKeyFor(secretBytes);
        this.expireMillis = properties.getExpireHours() * 3_600_000L;
    }

    public String generate(Long userId, String username, Integer role) {
        Date now = new Date();
        return Jwts.builder()
                .subject(String.valueOf(userId))
                .claim("username", username)
                .claim("role", role)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + expireMillis))
                .signWith(key)
                .compact();
    }

    public LoginUser parse(String token) {
        Claims claims = Jwts.parser().verifyWith(key).build()
                .parseSignedClaims(token).getPayload();
        return new LoginUser(Long.valueOf(claims.getSubject()),
                claims.get("username", String.class),
                claims.get("role", Integer.class));
    }
}