package com.safeshift.server.zone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.user.MeService;
import com.safeshift.server.user.Role;
import com.safeshift.server.user.User;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

/** 구역 추가·수정의 이름 중복·순서 규칙과 관리자 담당 구역 설정 규칙을 저장소 없이 검사한다. */
class ZoneServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-11T00:00:00Z");

    private final ZoneRepository zones = mock(ZoneRepository.class);
    private final MeService meService = mock(MeService.class);
    private final User manager = new User(2L, "M1", "관리자", "manager", "hash", Role.MANAGER);
    private final User worker = new User(1L, "W1", "작업자", "worker", "hash", Role.WORKER);
    private ZoneService service;

    @BeforeEach
    void setUp() {
        given(meService.find(2L)).willReturn(manager);
        given(meService.find(1L)).willReturn(worker);
        given(zones.saveAndFlush(any(Zone.class))).willAnswer(call -> call.getArgument(0));
        service = new ZoneService(zones, meService, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** 번호가 매겨진 구역을 만든다. */
    private static Zone zone(long id, String name, int order, boolean active) {
        Zone zone = new Zone(name, order, NOW);
        ReflectionTestUtils.setField(zone, "id", id);
        zone.activate(active);
        return zone;
    }

    /** [action]이 [status] ApiException으로 끝나는지 확인한다. */
    private static void assertFails(HttpStatus status, Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(status));
    }

    @Test
    void createTrimsNameAndPutsItLastWhenOrderIsMissing() {
        // 꺼진 구역까지 포함한 가장 큰 순서가 5다.
        given(zones.maxSortOrder()).willReturn(5);

        var created = service.create("  C동 입고 ", null);

        assertThat(created.zoneName()).isEqualTo("C동 입고");
        assertThat(created.sortOrder()).isEqualTo(6);
        assertThat(created.active()).isTrue();
    }

    @Test
    void duplicateNameIsConflict() {
        given(zones.existsByName("A동")).willReturn(true);
        given(zones.findById(2L)).willReturn(Optional.of(zone(2, "B동", 2, true)));
        given(zones.existsByNameAndIdNot("A동", 2L)).willReturn(true);

        assertFails(HttpStatus.CONFLICT, () -> service.create("A동", 1));
        assertFails(HttpStatus.CONFLICT, () -> service.update(2L, "A동", null, null));
        verify(zones, never()).saveAndFlush(any());
    }

    @Test
    void updateChangesOnlyGivenValues() {
        Zone b = zone(2, "B동", 2, true);
        given(zones.findById(2L)).willReturn(Optional.of(b));

        service.update(2L, null, null, false);

        assertThat(b.getName()).isEqualTo("B동");
        assertThat(b.getSortOrder()).isEqualTo(2);
        assertThat(b.isActive()).isFalse();
        assertFails(HttpStatus.NOT_FOUND, () -> service.update(9L, "X", null, null));
    }

    @Test
    void managerCanPickOnlyActiveZoneOrNone() {
        given(zones.findById(1L)).willReturn(Optional.of(zone(1, "A동 상차", 1, true)));
        given(zones.findById(3L)).willReturn(Optional.of(zone(3, "C동 입고", 3, false)));

        var picked = service.setManagedZone(2L, 1L);
        assertThat(picked.managedZoneName()).isEqualTo("A동 상차");
        assertThat(manager.getManagedZoneId()).isEqualTo(1L);

        assertFails(HttpStatus.BAD_REQUEST, () -> service.setManagedZone(2L, 3L));
        assertFails(HttpStatus.BAD_REQUEST, () -> service.setManagedZone(2L, 99L));
        assertThat(manager.getManagedZoneId()).isEqualTo(1L);

        service.setManagedZone(2L, null);
        assertThat(manager.getManagedZoneId()).isNull();
    }

    @Test
    void workerCannotHaveManagedZone() {
        assertFails(HttpStatus.FORBIDDEN, () -> service.setManagedZone(1L, 1L));
    }

    @Test
    void concurrentDuplicateNameIsConflictNotServerError() {
        // PR #46 리뷰 6: 두 요청이 동시에 같은 이름 조회를 통과해도, 두 번째 쓰기의 UNIQUE 위반은 409로 바뀐다.
        given(zones.saveAndFlush(any(Zone.class))).willThrow(new DataIntegrityViolationException("uq_zones_zone_name"));
        given(zones.findById(2L)).willReturn(Optional.of(zone(2, "B동", 2, true)));

        assertFails(HttpStatus.CONFLICT, () -> service.create("A동", 1));
        assertFails(HttpStatus.CONFLICT, () -> service.update(2L, "A동", null, null));
    }
}
