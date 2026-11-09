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
 * @param refreshGrace 갱신에 쓴 refresh 토큰을 더 받아 주는 시간. 갱신 응답이 폰에 못 가도 로그아웃되지 않게 한다
 */
@ConfigurationProperties("safeshift.jwt")
public record JwtProperties(String secret, Duration accessTtl, Duration refreshTtl, Duration refreshGrace) {

    // HS256 키는 최소 32바이트여야 한다.
    private static final int MIN_SECRET_BYTES = 32;

    public JwtProperties {
        if (secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            throw new IllegalArgumentException("JWT_SECRET 환경 변수에 32바이트 이상의 키를 넣어야 합니다");
        }
        if (refreshGrace.isNegative() || refreshGrace.compareTo(refreshTtl) >= 0) {
            throw new IllegalArgumentException("JWT_REFRESH_GRACE는 0 이상, JWT_REFRESH_TTL보다 짧아야 합니다");
        }
    }

    /** 서명과 검증에 쓰는 HS256 키. */
    public SecretKey secretKey() {
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }
}
