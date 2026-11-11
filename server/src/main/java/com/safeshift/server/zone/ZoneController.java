package com.safeshift.server.zone;

import com.safeshift.server.common.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근무 구역 API(7단계). 사용 중인 구역 목록은 로그인한 누구나, 구역 관리와 담당 구역 설정은 관리자만 부른다
 * (/api/manager/**는 SecurityConfig가 MANAGER로 막는다).
 */
@RestController
public class ZoneController {

    // 이름이 공백만이면 막는다. 앞뒤 공백은 서비스가 지운다.
    private static final String NOT_ONLY_SPACES = "(?s).*\\S.*";

    private final ZoneService service;

    public ZoneController(ZoneService service) {
        this.service = service;
    }

    /** POST /api/manager/zones 요청. 순서를 비우면 맨 뒤에 둔다. */
    record CreateZoneRequest(@NotBlank @Size(max = 50) String zoneName, Integer sortOrder) {
    }

    /** PATCH /api/manager/zones/{zoneId} 요청. 비운 값은 바꾸지 않는다. */
    record UpdateZoneRequest(@Size(max = 50) @Pattern(regexp = NOT_ONLY_SPACES) String zoneName,
            Integer sortOrder, Boolean active) {
    }

    /** PATCH /api/manager/me/zone 요청. zoneId가 null이면 담당 구역 없음이다. */
    record ManagedZoneRequest(Long zoneId) {
    }

    /** 사용 중인 구역 목록. 작업자 근무 시작 설문 블록용이며 폰이 캐시해 오프라인에서도 보여 준다. */
    @GetMapping("/api/zones")
    public ApiResponse<List<ZoneService.ZoneView>> activeZones() {
        return ApiResponse.ok(service.activeZones());
    }

    /** 꺼진 구역까지 모든 구역. 관리자 구역 관리 화면과 구역 필터용이다. */
    @GetMapping("/api/manager/zones")
    public ApiResponse<List<ZoneService.ZoneView>> allZones() {
        return ApiResponse.ok(service.allZones());
    }

    /** 구역 추가. */
    @PostMapping("/api/manager/zones")
    public ApiResponse<ZoneService.ZoneView> create(@Valid @RequestBody CreateZoneRequest request) {
        return ApiResponse.ok(service.create(request.zoneName(), request.sortOrder()));
    }

    /** 구역 이름·순서 수정과 사용 끄기·켜기. 지우는 API는 두지 않는다. */
    @PatchMapping("/api/manager/zones/{zoneId}")
    public ApiResponse<ZoneService.ZoneView> update(@PathVariable long zoneId,
            @Valid @RequestBody UpdateZoneRequest request) {
        return ApiResponse.ok(service.update(zoneId, request.zoneName(), request.sortOrder(), request.active()));
    }

    /** 관리자가 설정 화면에서 고른 담당 구역을 저장한다. 본문 {"zoneId": null}이면 담당 구역을 비운다. */
    @PatchMapping("/api/manager/me/zone")
    public ApiResponse<ZoneService.ManagedZoneView> setManagedZone(@AuthenticationPrincipal Jwt jwt,
            @RequestBody ManagedZoneRequest request) {
        return ApiResponse.ok(service.setManagedZone(Long.parseLong(jwt.getSubject()), request.zoneId()));
    }
}
