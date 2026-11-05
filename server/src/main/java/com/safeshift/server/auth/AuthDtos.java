package com.safeshift.server.auth;

import com.safeshift.server.user.Role;
import jakarta.validation.constraints.NotBlank;

/** 인증 API의 요청·응답 형식. */
final class AuthDtos {

    private AuthDtos() {
    }

    /** POST /api/auth/login 요청. */
    record LoginRequest(@NotBlank String loginId, @NotBlank String password) {
    }

    /** POST /api/auth/refresh 요청. */
    record RefreshRequest(@NotBlank String refreshToken) {
    }

    /** 로그인과 토큰 갱신의 공통 응답. */
    record TokenResponse(String accessToken, String refreshToken, Long userId, String loginId, String name, Role role) {
    }
}
