package com.safeshift.server.schedule;

import com.safeshift.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근무 시간표 API(10단계). /api/worker/**는 WORKER, /api/manager/**는 MANAGER만 부른다(SecurityConfig).
 * 형식은 docs/guide.md "서버 API".
 */
@RestController
public class ScheduleController {

    private final ScheduleService service;

    public ScheduleController(ScheduleService service) {
        this.service = service;
    }

    /** PUT /api/manager/schedules/{date} 요청. zoneId가 null이면 전체 값이다. 범위 검사는 서비스가 한다. */
    record PutScheduleRequest(Long zoneId, @NotNull Integer workMinutes, @NotNull Integer breakMinutes) {
    }

    /** 작업자 오늘 시간표. 폰이 근무 시작 때 부르고, 실패하면 마지막으로 받은 값을 쓴다. */
    @GetMapping("/api/worker/schedule")
    public ApiResponse<ScheduleService.WorkerScheduleView> workerSchedule(@RequestParam(required = false) Long zoneId) {
        return ApiResponse.ok(service.forWorker(zoneId));
    }

    /** 관리자 조회: 날짜·구역별 최신 시간표. zoneId를 주면 그 구역 값과 전체 값만 준다. */
    @GetMapping("/api/manager/schedules")
    public ApiResponse<List<ScheduleService.ManagerScheduleView>> managerSchedules(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Long zoneId) {
        return ApiResponse.ok(service.forManager(from, to, zoneId));
    }

    /** 관리자 입력: 그 날짜·구역에 새 행을 더한다. */
    @PutMapping("/api/manager/schedules/{date}")
    public ApiResponse<ScheduleService.ManagerScheduleView> putSchedule(@AuthenticationPrincipal Jwt jwt,
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @Valid @RequestBody PutScheduleRequest request) {
        return ApiResponse.ok(service.put(Long.parseLong(jwt.getSubject()), date, request.zoneId(),
                request.workMinutes(), request.breakMinutes()));
    }
}
