package com.safeshift.server.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.user.Role;
import com.safeshift.server.user.User;
import com.safeshift.server.user.UserRepository;
import com.safeshift.server.zone.ZoneRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

/** 근무 시간표 고르기(구역 값·전체 값·이어 쓰기·기본값)와 관리자 입력 검사를 저장소 없이 검사한다. */
class ScheduleServiceTest {

    // 2026-11-16 00:30 KST(= 11-15 15:30 UTC). 서버 UTC 날짜와 한국 날짜가 다른 때라 한국 날짜를 쓰는지 본다.
    private static final Instant NOW = Instant.parse("2026-11-15T15:30:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 16);

    private final WorkScheduleRepository schedules = mock(WorkScheduleRepository.class);
    private final ZoneRepository zones = mock(ZoneRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private ScheduleService service;

    @BeforeEach
    void setUp() {
        given(schedules.save(any(WorkSchedule.class))).willAnswer(call -> {
            WorkSchedule row = call.getArgument(0);
            ReflectionTestUtils.setField(row, "id", 100L);
            return row;
        });
        given(zones.existsById(1L)).willReturn(true);
        User manager = new User(2L, "M1", "관리자", "manager", "hash", Role.MANAGER);
        given(users.findById(2L)).willReturn(Optional.of(manager));
        given(users.findAllById(any())).willReturn(List.of(manager));
        service = new ScheduleService(schedules, zones, users, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** 번호가 매겨진 시간표 행을 만든다. */
    private static WorkSchedule row(long id, LocalDate date, Long zoneId, int work, int rest) {
        WorkSchedule row = new WorkSchedule(date, zoneId, work, rest, 2L, NOW);
        ReflectionTestUtils.setField(row, "id", id);
        return row;
    }

    /** 구역 값과 전체 값 저장소 응답을 정한다. */
    private void stored(WorkSchedule zoneValue, WorkSchedule allValue) {
        given(schedules.findFirstByZoneIdAndWorkDateLessThanEqualOrderByWorkDateDescIdDesc(1L, TODAY))
                .willReturn(Optional.ofNullable(zoneValue));
        given(schedules.findFirstByZoneIdIsNullAndWorkDateLessThanEqualOrderByWorkDateDescIdDesc(TODAY))
                .willReturn(Optional.ofNullable(allValue));
    }

    @Test
    void defaultWhenNothingEntered() {
        stored(null, null);
        ScheduleService.WorkerScheduleView view = service.forWorker(1L);
        assertThat(view.scheduleId()).isNull();
        assertThat(view.workDate()).isEqualTo(TODAY);
        assertThat(view.workMinutes()).isEqualTo(50);
        assertThat(view.breakMinutes()).isEqualTo(10);
        assertThat(view.source()).isEqualTo(ScheduleService.Source.DEFAULT);
        assertThat(view.lunchStartMinutes()).isEqualTo(240);
        assertThat(view.lunchMinutes()).isEqualTo(60);
    }

    @Test
    void zoneValueWinsOnSameDate() {
        stored(row(3, TODAY, 1L, 60, 20), row(4, TODAY, null, 90, 15));
        ScheduleService.WorkerScheduleView view = service.forWorker(1L);
        assertThat(view.scheduleId()).isEqualTo(3L);
        assertThat(view.workMinutes()).isEqualTo(60);
        assertThat(view.source()).isEqualTo(ScheduleService.Source.SET);
    }

    @Test
    void newerAllValueBeatsOlderZoneValue() {
        // "그날 이전 가장 최근 날짜"의 값: 어제 전체 값이 사흘 전 구역 값보다 최근이다.
        stored(row(3, TODAY.minusDays(3), 1L, 60, 20), row(4, TODAY.minusDays(1), null, 90, 15));
        ScheduleService.WorkerScheduleView view = service.forWorker(1L);
        assertThat(view.scheduleId()).isEqualTo(4L);
        assertThat(view.source()).isEqualTo(ScheduleService.Source.CARRIED);
    }

    @Test
    void noZoneUsesAllValue() {
        stored(null, row(4, TODAY, null, 40, 10));
        ScheduleService.WorkerScheduleView view = service.forWorker(null);
        assertThat(view.scheduleId()).isEqualTo(4L);
        verify(schedules, never()).findFirstByZoneIdAndWorkDateLessThanEqualOrderByWorkDateDescIdDesc(any(), any());
    }

    @Test
    void putValidatesRangeDateAndZone() {
        assertFails(HttpStatus.BAD_REQUEST, () -> service.put(2L, TODAY.minusDays(1), null, 60, 15));
        // 10분 단위가 아니면(55분), 2시간 미만을 넘으면(120분) 거절한다.
        assertFails(HttpStatus.BAD_REQUEST, () -> service.put(2L, TODAY, null, 55, 15));
        assertFails(HttpStatus.BAD_REQUEST, () -> service.put(2L, TODAY, null, 120, 15));
        assertFails(HttpStatus.BAD_REQUEST, () -> service.put(2L, TODAY, null, 60, 31));
        // 휴식은 5분 단위다(C-10, 2026-11-26). 12분은 거절하고 15·25분은 받는다.
        assertFails(HttpStatus.BAD_REQUEST, () -> service.put(2L, TODAY, null, 60, 12));
        service.put(2L, TODAY, null, 60, 25);
        assertFails(HttpStatus.NOT_FOUND, () -> service.put(2L, TODAY, 9L, 60, 15));
        // 기본값 50분 / 10분과 최대 110분도 관리자가 입력할 수 있다(PR #76 리뷰).
        service.put(2L, TODAY, null, 50, 10);
        service.put(2L, TODAY, null, 110, 10);
        // 이 과제의 현장 시간표(1시간 40분 / 20분).
        ScheduleService.ManagerScheduleView saved = service.put(2L, TODAY, 1L, 100, 20);
        assertThat(saved.scheduleId()).isEqualTo(100L);
        assertThat(saved.createdByName()).isEqualTo("관리자");
    }

    @Test
    void managerListKeepsLatestPerDateAndZone() {
        given(schedules.findByWorkDateBetweenOrderByWorkDateAscIdAsc(TODAY, TODAY.plusDays(1))).willReturn(List.of(
                row(1, TODAY, null, 60, 15), row(2, TODAY, 1L, 40, 10), row(3, TODAY, null, 90, 20),
                row(4, TODAY.plusDays(1), 2L, 30, 10)));
        List<ScheduleService.ManagerScheduleView> all = service.forManager(TODAY, TODAY.plusDays(1), null);
        assertThat(all).extracting(ScheduleService.ManagerScheduleView::scheduleId).containsExactly(3L, 2L, 4L);
        // 구역을 고르면 그 구역 값과 전체 값만 준다.
        List<ScheduleService.ManagerScheduleView> zone1 = service.forManager(TODAY, TODAY.plusDays(1), 1L);
        assertThat(zone1).extracting(ScheduleService.ManagerScheduleView::scheduleId).containsExactly(3L, 2L);
        assertFails(HttpStatus.BAD_REQUEST, () -> service.forManager(TODAY, TODAY.minusDays(1), null));
    }

    /** [action]이 [status]의 ApiException을 던지는지 본다. */
    private static void assertFails(HttpStatus status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(status));
    }
}
