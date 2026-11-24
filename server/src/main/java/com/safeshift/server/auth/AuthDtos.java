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

    /**
     * POST /api/auth/logout/session 요청. 이 refresh 토큰 하나만 끝낸다(웹 대시보드 로그아웃, 2026-11-23).
     * 같은 관리자의 폰 로그인과 FCM 토큰은 그대로 둔다.
     */
    record SessionLogoutRequest(@NotBlank String refreshToken) {
    }

    /** POST /api/auth/password 요청. 새 비밀번호 규칙은 {@link PasswordPolicy}가 검사한다. */
    record ChangePasswordRequest(@NotBlank String currentPassword, @NotBlank String newPassword) {
    }

    /** 로그인과 토큰 갱신의 공통 응답. */
    record TokenResponse(String accessToken, String refreshToken, Long userId, String loginId, String name, Role role) {
    }
}
