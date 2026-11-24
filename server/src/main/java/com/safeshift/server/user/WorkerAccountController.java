package com.safeshift.server.user;

import com.safeshift.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 작업자 첫 로그인 흐름의 수집 동의와 워치 등록 API. 경로가 /api/worker라 작업자 토큰만 쓸 수 있다. */
@RestController
@RequestMapping("/api/worker")
public class WorkerAccountController {

    private final WorkerAccountService service;

    public WorkerAccountController(WorkerAccountService service) {
        this.service = service;
    }

    /** POST /api/worker/devices 요청. 노드 id는 폰이 Wear OS에서 받은 값이다. */
    record RegisterWatchRequest(@NotBlank @Size(max = 64) String nodeId) {
    }

    /** 등록 워치 응답. 등록 전이면 nodeId가 null이다. */
    record WatchResponse(String nodeId) {
    }

    /** 수집 동의를 남긴다. 동의하지 않으면 폰이 로그아웃하므로 거절은 기록하지 않는다. */
    @PostMapping("/consent")
    public ApiResponse<Void> agreeConsent(@AuthenticationPrincipal Jwt jwt) {
        service.agreeConsent(Long.parseLong(jwt.getSubject()));
        return ApiResponse.ok(null);
    }

    /**
     * 수집 동의를 철회한다(14단계). 근무 중이면 409에 data.code = ON_DUTY를 싣는다. 폰은 성공하면 이 폰의 생체 데이터를 지운다.
     */
    @PostMapping("/consent/withdraw")
    public ApiResponse<Void> withdrawConsent(@AuthenticationPrincipal Jwt jwt) {
        service.withdrawConsent(Long.parseLong(jwt.getSubject()));
        return ApiResponse.ok(null);
    }

    /** 계정에 워치를 등록한다. 이미 있으면 바꾼다('워치 다시 등록'). */
    @PostMapping("/devices")
    public ApiResponse<WatchResponse> registerWatch(@AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody RegisterWatchRequest request) {
        String nodeId = service.registerWatch(Long.parseLong(jwt.getSubject()), request.nodeId());
        return ApiResponse.ok(new WatchResponse(nodeId));
    }

    /** 계정에 등록된 워치를 돌려준다. */
    @GetMapping("/devices/me")
    public ApiResponse<WatchResponse> myWatch(@AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.ok(new WatchResponse(service.watchNodeId(Long.parseLong(jwt.getSubject()))));
    }
}
