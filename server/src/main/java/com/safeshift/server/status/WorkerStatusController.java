package com.safeshift.server.status;

import com.safeshift.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 작업자 폰의 상태 엔진이 부르는 API(6단계, 7단계에 근무 버튼·구역·워치 배터리, 9단계에 SOS 취소·위치를 더함).
 * 폰 네이티브 서비스가 outbox 순서대로 보낸다.
 */
@RestController
@RequestMapping("/api/worker")
public class WorkerStatusController {

    // client_event_id는 폰이 만든 UUID 문자열이다.
    private static final String UUID_PATTERN = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$";

    private final WorkerStatusService service;

    public WorkerStatusController(WorkerStatusService service) {
        this.service = service;
    }

    /**
     * PUT /api/worker/status 요청. changedAt은 폰 시각(ISO-8601)이다. sosCancelled는 작업자가 SOS를 직접 취소한 보고에만
     * 참으로 보낸다(9단계, 생략하면 거짓). 이때 reasons에 SOS가 있으면 400이다.
     */
    record StatusRequest(@NotNull WorkerStatus.Status status, @NotNull @Size(max = 10) List<String> reasons,
            @NotNull Instant changedAt, @NotNull @Pattern(regexp = UUID_PATTERN) String clientEventId,
            Boolean sosCancelled) {
    }

    /**
     * 상태 보고 응답. applied가 거짓이면 오래되었거나 이미 받은 보고라 버린 것이다. sosCancelled는 이 보고로 SOS 알림을
     * 취소했는지다(관리자가 먼저 대응 완료했으면 거짓).
     */
    record StatusResponse(boolean applied, List<ReasonCode> alerted, boolean sosCancelled) {
    }

    /**
     * PUT /api/worker/sos/location 요청(9단계). clientEventId는 SOS를 연 상태 보고의 번호, 위치는 위도·경도(도)만 보낸다
     * (2026-11-12 팀 결정).
     */
    record SosLocationRequest(@NotNull @Pattern(regexp = UUID_PATTERN) String clientEventId,
            @NotNull @DecimalMin("-90") @DecimalMax("90") BigDecimal latitude,
            @NotNull @DecimalMin("-180") @DecimalMax("180") BigDecimal longitude) {
    }

    /** SOS 위치 응답. applied가 거짓이면 이미 위치가 있어 남기지 않은 것이다. */
    record SosLocationResponse(boolean applied) {
    }

    /**
     * PUT /api/worker/phase 요청. workEvent(누른 버튼)와 zoneId(근무 시작 설문의 구역)는 7단계부터 보내며 생략할 수 있다.
     * 모르는 zoneId는 거절하지 않고 구역 없이 기록한다. scheduleId(근무 시작 때 받은 근무 시간표)는 10단계부터 근무 시작에
     * 보내며, 모르는 번호도 거절하지 않고 시간표 없이 기록한다.
     */
    record PhaseRequest(@NotNull WorkPhase phase, WorkEvent workEvent, Long zoneId, Long scheduleId,
            @NotNull Instant changedAt,
            @NotNull @Pattern(regexp = UUID_PATTERN) String clientEventId) {
    }

    /** 근무 단계 응답. */
    record PhaseResponse(boolean applied) {
    }

    /**
     * POST /api/worker/heartbeat 요청. 본문이 없어도 된다. 7단계부터 워치 배터리(0~100)와 충전 여부,
     * 폰이 그 값을 받은 시각, 폰이 워치 데이터를 마지막으로 받은 시각을 더한다(모두 폰 시각, 생략 가능).
     * 배터리가 범위를 벗어나도 400으로 거절하지 않는다(PR #46 리뷰 2). 하트비트 시각과 동의 응답을 잃지 않게
     * 서비스가 그 값만 없는 것으로 본다. sentAt은 폰이 하트비트를 보낸 폰 시각이며, 서버는 이것으로 폰 시각을 서버
     * 시계로 고쳐 저장한다(PR #51 리뷰 8, 생략 가능).
     */
    record HeartbeatRequest(Boolean watchConnected, Integer watchBattery, Boolean watchCharging,
            Instant watchBatteryAt, Instant watchLastReceivedAt, Instant sentAt) {
    }

    /**
     * 하트비트 응답. 폰은 consentAgreed가 거짓이면 저장을 멈추고 다시 동의 알림을 띄운다(7단계). sos는 그 작업자의 마지막
     * SOS 알림 상태이고 보낸 적이 없으면 null이다(9단계). FCM으로 받는 확인·해제를 놓쳐도 1분 안에 따라잡게 한다.
     * vital은 마지막 생체 이상 알림 상태이고 없으면 null이다(11단계). 대응 완료(RESOLVED)면 폰이 생체 이상 사유를 닫는다.
     */
    record HeartbeatResponse(boolean consentAgreed, WorkerStatusService.SosState sos, WorkerStatusService.VitalState vital) {
    }

    /** 사유가 열리거나 닫힐 때마다 폰이 보내는 상태. */
    @PutMapping("/status")
    public ApiResponse<StatusResponse> reportStatus(@AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody StatusRequest request) {
        WorkerStatusService.StatusResult result = service.reportStatus(Long.parseLong(jwt.getSubject()),
                request.status(), request.reasons(), request.changedAt(), request.clientEventId(),
                Boolean.TRUE.equals(request.sosCancelled()));
        return ApiResponse.ok(new StatusResponse(result.applied(), result.alerted(), result.sosCancelled()));
    }

    /** SOS를 누른 때의 위치. SOS 보고 뒤에 따로 온다. 그 SOS 알림이 없으면 404다. */
    @PutMapping("/sos/location")
    public ApiResponse<SosLocationResponse> reportSosLocation(@AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody SosLocationRequest request) {
        boolean applied = service.reportSosLocation(Long.parseLong(jwt.getSubject()), request.clientEventId(),
                request.latitude(), request.longitude());
        return ApiResponse.ok(new SosLocationResponse(applied));
    }

    /** 근무 시작·종료, 휴게 시작·종료. 근무 시작은 수집 동의가 없으면 403(data.code = CONSENT_REQUIRED)이다. */
    @PutMapping("/phase")
    public ApiResponse<PhaseResponse> reportPhase(@AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody PhaseRequest request) {
        boolean applied = service.reportPhase(Long.parseLong(jwt.getSubject()), request.phase(),
                request.workEvent(), request.zoneId(), request.scheduleId(), request.changedAt(),
                request.clientEventId());
        return ApiResponse.ok(new PhaseResponse(applied));
    }

    /** 1분마다 오는 하트비트. 마지막 시각과 워치 배터리를 남기고 그 계정의 동의 여부를 돌려준다. */
    @PostMapping("/heartbeat")
    public ApiResponse<HeartbeatResponse> heartbeat(@AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody(required = false) HeartbeatRequest request) {
        WorkerStatusService.HeartbeatInput input = request == null
                ? new WorkerStatusService.HeartbeatInput(null, null, null, null, null, null)
                : new WorkerStatusService.HeartbeatInput(request.watchConnected(), request.watchBattery(),
                        request.watchCharging(), request.watchBatteryAt(), request.watchLastReceivedAt(),
                        request.sentAt());
        long userId = Long.parseLong(jwt.getSubject());
        boolean consentAgreed = service.heartbeat(userId, input);
        return ApiResponse.ok(new HeartbeatResponse(consentAgreed, service.sosState(userId), service.vitalState(userId)));
    }
}
