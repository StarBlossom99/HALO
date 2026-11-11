package com.safeshift.server.zone;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.user.MeService;
import com.safeshift.server.user.Role;
import com.safeshift.server.user.User;
import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 근무 구역 조회·추가·수정과 관리자 담당 구역 설정(7단계). 구역은 한 단계이고 지우지 않으며 사용을 끈다
 * (docs/guide.md "서버 API").
 */
@Service
public class ZoneService {

    private final ZoneRepository zones;
    private final MeService meService;
    private final Clock clock;

    @Autowired
    public ZoneService(ZoneRepository zones, MeService meService) {
        this(zones, meService, Clock.systemUTC());
    }

    /** 테스트에서 서버 시각을 고정할 때 쓴다. */
    ZoneService(ZoneRepository zones, MeService meService, Clock clock) {
        this.zones = zones;
        this.meService = meService;
        this.clock = clock;
    }

    /** 응답에 쓰는 구역 하나. */
    public record ZoneView(Long zoneId, String zoneName, int sortOrder, boolean active) {

        static ZoneView of(Zone zone) {
            return new ZoneView(zone.getId(), zone.getName(), zone.getSortOrder(), zone.isActive());
        }
    }

    /** 관리자 담당 구역 설정 결과. 담당 구역이 없으면 둘 다 null이다. */
    public record ManagedZoneView(Long managedZoneId, String managedZoneName) {
    }

    /** 사용 중인 구역 목록(표시 순서). 작업자 근무 시작 설문 블록용이다. */
    @Transactional(readOnly = true)
    public List<ZoneView> activeZones() {
        return zones.findByActiveTrueOrderBySortOrderAscIdAsc().stream().map(ZoneView::of).toList();
    }

    /** 꺼진 구역까지 모든 구역(표시 순서). 관리자 구역 관리 화면과 구역 필터용이다. */
    @Transactional(readOnly = true)
    public List<ZoneView> allZones() {
        return zones.findAllByOrderBySortOrderAscIdAsc().stream().map(ZoneView::of).toList();
    }

    /** 구역을 추가한다. 순서를 비우면 맨 뒤에 둔다. 같은 이름이 있으면 409다. */
    @Transactional
    public ZoneView create(String rawName, Integer sortOrder) {
        String name = rawName.trim();
        if (zones.existsByName(name)) {
            throw new ApiException(HttpStatus.CONFLICT, "같은 이름의 구역이 있습니다");
        }
        int order = sortOrder != null ? sortOrder : zones.maxSortOrder() + 1;
        return ZoneView.of(saveUnique(new Zone(name, order, clock.instant())));
    }

    /** 구역 이름·순서·사용 여부를 바꾼다. 비운 값은 그대로 둔다. 없는 구역은 404, 같은 이름이 있으면 409다. */
    @Transactional
    public ZoneView update(long zoneId, String rawName, Integer sortOrder, Boolean active) {
        Zone zone = zones.findById(zoneId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "구역을 찾을 수 없습니다"));
        if (rawName != null) {
            String name = rawName.trim();
            if (zones.existsByNameAndIdNot(name, zoneId)) {
                throw new ApiException(HttpStatus.CONFLICT, "같은 이름의 구역이 있습니다");
            }
            zone.rename(name);
        }
        if (sortOrder != null) {
            zone.reorder(sortOrder);
        }
        // 끈 구역을 담당 구역으로 둔 관리자는 값을 그대로 두고 화면에 '사용 안 함'으로 보인다(2026-11-10).
        if (active != null) {
            zone.activate(active);
        }
        return ZoneView.of(saveUnique(zone));
    }

    /**
     * 구역을 바로 DB에 써서 이름 UNIQUE 위반을 이 자리에서 409로 바꾼다(PR #46 리뷰 6). 같은 이름 조회는 위에서 하지만,
     * 두 요청이 동시에 오면 둘 다 조회를 통과하고 두 번째 쓰기가 uq_zones_zone_name에 막힌다. 트랜잭션 끝에 쓰면
     * 이 예외가 500으로 나가므로 saveAndFlush로 여기서 쓴다. 이 테이블의 다른 제약은 이름 UNIQUE뿐이다.
     */
    private Zone saveUnique(Zone zone) {
        try {
            return zones.saveAndFlush(zone);
        } catch (DataIntegrityViolationException e) {
            throw new ApiException(HttpStatus.CONFLICT, "같은 이름의 구역이 있습니다");
        }
    }

    /**
     * 관리자 [managerId]의 담당 구역을 바꾼다. null이면 담당 구역 없음(처음부터 전체)이다. 사용 중인 구역만 고를 수 있어
     * 없거나 꺼진 구역은 400이다. 경로가 /api/manager라 관리자만 부르지만, ck_users_managed_zone에 막혀
     * 트랜잭션이 실패하지 않게 계정 역할도 다시 확인한다.
     */
    @Transactional
    public ManagedZoneView setManagedZone(long managerId, Long zoneId) {
        User manager = meService.find(managerId);
        if (manager.getRole() != Role.MANAGER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "권한이 없습니다");
        }
        if (zoneId == null) {
            manager.assignManagedZone(null);
            return new ManagedZoneView(null, null);
        }
        Zone zone = zones.findById(zoneId).filter(Zone::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST, "사용 중인 구역만 고를 수 있습니다"));
        manager.assignManagedZone(zone.getId());
        return new ManagedZoneView(zone.getId(), zone.getName());
    }
}
