package com.safeshift.server.user;

import com.safeshift.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 로그인한 사람의 정보 API. */
@RestController
public class MeController {

    private final MeService meService;

    public MeController(MeService meService) {
        this.meService = meService;
    }

    /** PUT /api/me/fcm-token 요청. 토큰 길이는 V7 열(512자)까지다. */
    record FcmTokenRequest(@NotBlank @Size(max = 512) String token) {
    }

    /** access 토큰의 계정 정보를 돌려준다. */
    @GetMapping("/api/me")
    public ApiResponse<MeResponse> me(@AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.ok(meService.getMe(Long.parseLong(jwt.getSubject())));
    }

    /** 이 폰의 FCM 토큰을 등록한다(8단계). 작업자·관리자 모두 부른다. */
    @PutMapping("/api/me/fcm-token")
    public ApiResponse<Void> registerFcmToken(@AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody FcmTokenRequest request) {
        meService.registerFcmToken(Long.parseLong(jwt.getSubject()), request.token());
        return ApiResponse.ok(null);
    }

    /** 이 계정의 FCM 토큰을 지운다(로그아웃 직전, 8단계). */
    @DeleteMapping("/api/me/fcm-token")
    public ApiResponse<Void> clearFcmToken(@AuthenticationPrincipal Jwt jwt) {
        meService.clearFcmToken(Long.parseLong(jwt.getSubject()));
        return ApiResponse.ok(null);
    }
}
