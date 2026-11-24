package com.safeshift.server.auth;

import com.safeshift.server.auth.AuthDtos.ChangePasswordRequest;
import com.safeshift.server.auth.AuthDtos.LoginRequest;
import com.safeshift.server.auth.AuthDtos.RefreshRequest;
import com.safeshift.server.auth.AuthDtos.SessionLogoutRequest;
import com.safeshift.server.auth.AuthDtos.TokenResponse;
import com.safeshift.server.common.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 로그인, 토큰 갱신, 로그아웃 API. */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    /** 아이디와 비밀번호로 토큰을 발급한다. */
    @PostMapping("/login")
    public ApiResponse<TokenResponse> login(@Valid @RequestBody LoginRequest request) {
        return ApiResponse.ok(authService.login(request.loginId(), request.password()));
    }

    /** refresh 토큰을 새 토큰 쌍으로 바꾼다. */
    @PostMapping("/refresh")
    public ApiResponse<TokenResponse> refresh(@Valid @RequestBody RefreshRequest request) {
        return ApiResponse.ok(authService.refresh(request.refreshToken()));
    }

    /** 비밀번호를 바꾼다. 첫 로그인의 임시 비밀번호 변경도 이 API로 한다. 역할과 상관없이 쓸 수 있다. */
    @PostMapping("/password")
    public ApiResponse<Void> changePassword(@AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody ChangePasswordRequest request) {
        authService.changePassword(Long.parseLong(jwt.getSubject()), request.currentPassword(), request.newPassword());
        return ApiResponse.ok(null);
    }

    /** access 토큰의 계정을 로그아웃한다. */
    @PostMapping("/logout")
    public ApiResponse<Void> logout(@AuthenticationPrincipal Jwt jwt) {
        authService.logout(Long.parseLong(jwt.getSubject()));
        return ApiResponse.ok(null);
    }

    /** 보낸 refresh 토큰의 세션 하나만 로그아웃한다. 웹 대시보드가 쓴다(폰 로그인·FCM 토큰은 남김). */
    @PostMapping("/logout/session")
    public ApiResponse<Void> logoutSession(@AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody SessionLogoutRequest request) {
        authService.logoutSession(Long.parseLong(jwt.getSubject()), request.refreshToken());
        return ApiResponse.ok(null);
    }
}
