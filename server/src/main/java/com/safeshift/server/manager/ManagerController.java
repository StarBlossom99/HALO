package com.safeshift.server.manager;

import com.safeshift.server.common.ApiResponse;
import com.safeshift.server.status.Alert;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 관리자 화면 API(7단계). /api/manager/**라 관리자 토큰만 부를 수 있다. 푸시가 없는 동안 폰은 화면을 열 때,
 * 당겨서 새로고침할 때, 15초마다 부른다. 기간 조건은 ISO-8601 시각(예: 2026-11-11T00:00:00Z)이다.
 */
@RestController
@RequestMapping("/api/manager")
public class ManagerController {

    private final ManagerService service;

    public ManagerController(ManagerService service) {
        this.service = service;
    }

    /**
     * PATCH /api/manager/alerts/{alertId} 요청. 대응 완료(RESOLVED)는 처리 결과와 메모가 있어야 한다(메모 필수는 2026-11-11).
     * 메모는 255자까지다(V6 `resolution_note` 열 길이. 시안은 500자).
     */
    record AlertUpdateRequest(@NotNull Alert.AlertStatus alertStatus, Alert.ResolutionResult resolutionResult,
            @Size(max = 255) String resolutionNote) {
    }

    /** 현황 숫자. zoneId가 있으면 그 구역에서 근무 중인 작업자만 센다. */
    @GetMapping("/dashboard")
    public ApiResponse<ManagerService.DashboardView> dashboard(@RequestParam(required = false) Long zoneId) {
        return ApiResponse.ok(service.dashboard(zoneId));
    }

    /** 작업자 목록. zoneId가 있으면 그 구역에서 근무 중인 작업자만 보인다. */
    @GetMapping("/workers")
    public ApiResponse<List<ManagerService.WorkerView>> workers(@RequestParam(required = false) Long zoneId) {
        return ApiResponse.ok(service.workers(zoneId));
    }

    /** 작업자 상세. */
    @GetMapping("/workers/{userId}")
    public ApiResponse<ManagerService.WorkerView> worker(@PathVariable long userId) {
        return ApiResponse.ok(service.worker(userId));
    }

    /** 알림 한 건(8단계). 관리자가 푸시 알림을 눌러 앱을 열면 그 알림 상세를 띄울 때 쓴다. 없으면 404다. */
    @GetMapping("/alerts/{alertId}")
    public ApiResponse<ManagerService.AlertView> alert(@PathVariable long alertId) {
        return ApiResponse.ok(service.alert(alertId));
    }

    /** 알림 목록(최신순, 커서 페이지). 기간은 서버 수신 시각 기준 from 이상 to 미만이다. */
    @GetMapping("/alerts")
    public ApiResponse<ManagerService.AlertPage> alerts(@RequestParam(required = false) Long cursor,
            @RequestParam(required = false) Integer size, @RequestParam(required = false) Long userId,
            @RequestParam(required = false) Alert.AlertStatus status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to) {
        return ApiResponse.ok(service.alerts(cursor, size, userId, status, from, to));
    }

    /**
     * POST /api/manager/alerts/{alertId}/delivered 요청(8단계). receivedAt은 관리자 폰이 푸시를 받은 폰 시각,
     * sentAt은 이 보고를 보낸 폰 시각이다. 서버가 둘의 차이로 폰 시계를 서버 시계로 고친다(하트비트와 같은 방식).
     */
    record DeliveredRequest(@NotNull Instant receivedAt, Instant sentAt) {
    }

    /** 관리자 폰이 알림 푸시를 받았다고 보고한다. 처음 보고만 `delivered_at`에 남는다(통보 지연 측정). */
    @PostMapping("/alerts/{alertId}/delivered")
    public ApiResponse<ManagerService.DeliveredView> delivered(@PathVariable long alertId,
            @Valid @RequestBody DeliveredRequest request) {
        return ApiResponse.ok(service.markDelivered(alertId, request.receivedAt(), request.sentAt()));
    }

    /** 알림 확인·대응 완료. 처리자는 토큰의 관리자다. */
    @PatchMapping("/alerts/{alertId}")
    public ApiResponse<ManagerService.AlertView> updateAlert(@AuthenticationPrincipal Jwt jwt,
            @PathVariable long alertId, @Valid @RequestBody AlertUpdateRequest request) {
        return ApiResponse.ok(service.updateAlert(Long.parseLong(jwt.getSubject()), alertId, request.alertStatus(),
                request.resolutionResult(), request.resolutionNote()));
    }

    /** 근무 기록(최신 시작순, 페이지). 기간은 근무 시작 시각 기준 from 이상 to 미만이고 page는 0부터다. */
    @GetMapping("/shifts")
    public ApiResponse<ManagerService.ShiftPage> shifts(@RequestParam(required = false) Long userId,
            @RequestParam(required = false) Long zoneId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return ApiResponse.ok(service.shifts(userId, zoneId, from, to, page, size));
    }
}
