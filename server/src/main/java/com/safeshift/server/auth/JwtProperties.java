package com.safeshift.server.auth;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 토큰 설정(safeshift.jwt.*).
 *
 * @param secret     access 토큰 서명 키
 * @param accessTtl  access 토큰 유효 시간
 * @param refreshTtl refresh 토큰 유효 시간
 */
@ConfigurationProperties("safeshift.jwt")
public record JwtProperties(String secret, Duration accessTtl, Duration refreshTtl) {

    // HS256 키는 최소 32바이트여야 한다.
    private static final int MIN_SECRET_BYTES = 32;

    public JwtProperties {
        if (secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            throw new IllegalArgumentException("JWT_SECRET 환경 변수에 32바이트 이상의 키를 넣어야 합니다");
        }
    }

    /** 서명과 검증에 쓰는 HS256 키. */
    public SecretKey secretKey() {
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }
}
