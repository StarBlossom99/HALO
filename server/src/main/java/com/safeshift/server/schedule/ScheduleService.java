package com.safeshift.server.schedule;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.user.User;
import com.safeshift.server.user.UserRepository;
import com.safeshift.server.zone.ZoneRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 근무 시간표 입력·조회(2026-11-13 결정, 2026-11-16 10단계로 앞당김). 규칙은 docs/guide.md "서버 DB"·"서버 API".
 *
 * <ul>
 *   <li>작업자: 오늘(한국 날짜) 이전 가장 최근 날짜의 값을 쓴다. 그 날짜에 고른 구역 값이 있으면 구역 값, 없으면 전체 값이다.
 *       하나도 없으면 기본값(작업 50분, 휴식 10분, 2026-11-16 변경)이다.</li>
 *   <li>관리자: 오늘·앞으로의 날짜만, 모든 구역(전체 포함)에 입력한다. 같은 날짜·구역을 다시 넣으면 새 행이 그 값이 된다.</li>
 * </ul>
 * 점심(근무 시작 + 4시간부터 1시간)과 측정 주기(105초/15초)는 고정값으로 응답에만 실어 보낸다.
 */
@Service
public class ScheduleService {

    /** 근무 날짜를 정하는 시간대. 근무 날짜 = 근무 시작 날짜(한국)다. */
    public static final ZoneId KOREA = ZoneId.of("Asia/Seoul");

    // 한 번도 입력하지 않았을 때의 기본값(50분 / 10분). 아무것도 입력하지 않은 초기값이고, 이 과제의 현장 시간표
    // (팀이 2시간 주기로 맞춘 1시간 40분 / 20분, 고증 값 아님)는 관리자가 입력한다(2026-11-16). 관리자도 이 값을 다시 입력할 수 있다.
    static final int DEFAULT_WORK_MINUTES = 50;
    static final int DEFAULT_BREAK_MINUTES = 10;

    // 입력 범위. 작업은 10분 단위로 2시간 미만(2026-11-13 4차 결정, 2026-11-16 15분 단위에서 10분 단위로 바꿈).
    static final int MIN_WORK = 30;
    static final int MAX_WORK = 110;
    static final int WORK_STEP = 10;
    // 휴식은 5분 단위(C-10, 2026-11-26 팀 결정, 시안과 같음). 폰·웹 입력 화면도 5분씩 고른다.
    static final int MIN_BREAK = 10;
    static final int MAX_BREAK = 30;
    static final int BREAK_STEP = 5;

    // 점심은 근무 시작 4시간 뒤부터 1시간 고정이다.
    static final int LUNCH_START_MINUTES = 240;
    static final int LUNCH_MINUTES = 60;

    // 측정 주기(초). 서버 설정값 그대로 내려준다(14단계에서 설정으로 뺄 수 있음).
    static final int MEASURE_SECONDS = 105;
    static final int REST_SECONDS = 15;

    // 관리자가 한 번에 조회할 수 있는 최대 기간(일).
    static final int MAX_RANGE_DAYS = 366;

    private final WorkScheduleRepository schedules;
    private final ZoneRepository zones;
    private final UserRepository users;
    private final Clock clock;

    @Autowired
    public ScheduleService(WorkScheduleRepository schedules, ZoneRepository zones, UserRepository users) {
        this(schedules, zones, users, Clock.systemUTC());
    }

    /** 테스트에서 서버 시각을 고정할 때 쓴다. */
    ScheduleService(WorkScheduleRepository schedules, ZoneRepository zones, UserRepository users, Clock clock) {
        this.schedules = schedules;
        this.zones = zones;
        this.users = users;
        this.clock = clock;
    }

    /** 시간표를 어디서 가져왔는지. SET은 그날 입력, CARRIED는 앞 날짜 값을 이어 씀, DEFAULT는 입력이 없어 기본값. */
    public enum Source { SET, CARRIED, DEFAULT }

    /**
     * 작업자 폰이 근무 시작 때 받는 오늘 시간표. scheduleId는 근무 시작 보고에 넣어 work_shifts.schedule_id로 남긴다
     * (기본값이면 null). 점심·측정 주기는 고정값이다.
     */
    public record WorkerScheduleView(Long scheduleId, LocalDate workDate, int workMinutes, int breakMinutes,
            Source source, int lunchStartMinutes, int lunchMinutes, int measureSeconds, int restSeconds) {
    }

    /** 관리자 조회·입력 응답 하나. 날짜·구역별 최신 값과 입력한 관리자. zoneId가 null이면 전체 값이다. */
    public record ManagerScheduleView(Long scheduleId, LocalDate workDate, Long zoneId, int workMinutes,
            int breakMinutes, Long createdBy, String createdByName, Instant createdAt) {
    }

    /** 지금 한국 날짜. */
    LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), KOREA);
    }

    /**
     * 작업자의 오늘 시간표. [zoneId]는 근무 시작 설문에서 고른 구역이고, null이거나 모르는 번호면 전체 값을 쓴다
     * (근무 시작을 막지 않도록 404로 거절하지 않는다).
     */
    @Transactional(readOnly = true)
    public WorkerScheduleView forWorker(Long zoneId) {
        LocalDate today = today();
        Optional<WorkSchedule> zoneValue = zoneId == null ? Optional.empty()
                : schedules.findFirstByZoneIdAndWorkDateLessThanEqualOrderByWorkDateDescIdDesc(zoneId, today);
        Optional<WorkSchedule> allValue =
                schedules.findFirstByZoneIdIsNullAndWorkDateLessThanEqualOrderByWorkDateDescIdDesc(today);
        WorkSchedule chosen = pick(zoneValue.orElse(null), allValue.orElse(null));
        if (chosen == null) {
            return new WorkerScheduleView(null, today, DEFAULT_WORK_MINUTES, DEFAULT_BREAK_MINUTES, Source.DEFAULT,
                    LUNCH_START_MINUTES, LUNCH_MINUTES, MEASURE_SECONDS, REST_SECONDS);
        }
        Source source = chosen.getWorkDate().equals(today) ? Source.SET : Source.CARRIED;
        return new WorkerScheduleView(chosen.getId(), today, chosen.getWorkMinutes(), chosen.getBreakMinutes(), source,
                LUNCH_START_MINUTES, LUNCH_MINUTES, MEASURE_SECONDS, REST_SECONDS);
    }

    /** 가장 최근 날짜의 값을 고른다. 같은 날짜면 구역 값이 이긴다(그날 구역 값이 있으면 구역 값). */
    static WorkSchedule pick(WorkSchedule zoneValue, WorkSchedule allValue) {
        if (zoneValue == null) {
            return allValue;
        }
        if (allValue == null) {
            return zoneValue;
        }
        return allValue.getWorkDate().isAfter(zoneValue.getWorkDate()) ? allValue : zoneValue;
    }

    /**
     * 관리자 조회: [from]~[to] 날짜의 날짜·구역별 최신 값(이력은 빼고). [zoneId]를 주면 그 구역 값과 전체 값만 준다.
     * 기간이 거꾸로이거나 [MAX_RANGE_DAYS]일을 넘으면 400이다.
     */
    @Transactional(readOnly = true)
    public List<ManagerScheduleView> forManager(LocalDate from, LocalDate to, Long zoneId) {
        if (to.isBefore(from) || ChronoUnit.DAYS.between(from, to) >= MAX_RANGE_DAYS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "조회 기간은 " + MAX_RANGE_DAYS + "일 안에서 고릅니다");
        }
        // 날짜·구역마다 가장 큰 번호가 그 값이다. 행은 날짜·번호 순으로 오므로 뒤에 온 행이 덮는다.
        Map<String, WorkSchedule> latest = new LinkedHashMap<>();
        for (WorkSchedule row : schedules.findByWorkDateBetweenOrderByWorkDateAscIdAsc(from, to)) {
            if (zoneId != null && row.getZoneId() != null && !zoneId.equals(row.getZoneId())) {
                continue;
            }
            latest.put(row.getWorkDate() + "/" + row.getZoneId(), row);
        }
        Map<Long, String> names = users.findAllById(latest.values().stream().map(WorkSchedule::getCreatedBy)
                        .filter(Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(User::getId, User::getName, (a, b) -> a));
        return latest.values().stream()
                .sorted(Comparator.comparing(WorkSchedule::getWorkDate)
                        .thenComparing(WorkSchedule::getZoneId, Comparator.nullsFirst(Comparator.naturalOrder())))
                .map(row -> view(row, names::get))
                .toList();
    }

    /**
     * 관리자가 [date]의 [zoneId] 구역(null이면 전체) 시간표를 입력한다. 새 행을 더하고 그 행을 돌려준다.
     * 지난 날짜·범위 밖은 400, 없는 구역은 404다. 진행 중인 근무에는 적용되지 않는다(폰이 근무 시작 때만 받음).
     */
    @Transactional
    public ManagerScheduleView put(long managerId, LocalDate date, Long zoneId, int workMinutes, int breakMinutes) {
        if (date.isBefore(today())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "오늘이나 앞으로의 날짜만 입력할 수 있습니다");
        }
        if (workMinutes < MIN_WORK || workMinutes > MAX_WORK || workMinutes % WORK_STEP != 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "작업 시간은 30~110분, 10분 단위로 입력합니다");
        }
        if (breakMinutes < MIN_BREAK || breakMinutes > MAX_BREAK || breakMinutes % BREAK_STEP != 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "휴식 시간은 10~30분, 5분 단위로 입력합니다");
        }
        if (zoneId != null && !zones.existsById(zoneId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "구역을 찾을 수 없습니다");
        }
        WorkSchedule saved = schedules.save(
                new WorkSchedule(date, zoneId, workMinutes, breakMinutes, managerId, clock.instant()));
        String name = users.findById(managerId).map(User::getName).orElse(null);
        return view(saved, id -> name);
    }

    /** 응답 한 줄을 만든다. */
    private static ManagerScheduleView view(WorkSchedule row, Function<Long, String> nameOf) {
        return new ManagerScheduleView(row.getId(), row.getWorkDate(), row.getZoneId(), row.getWorkMinutes(),
                row.getBreakMinutes(), row.getCreatedBy(), nameOf.apply(row.getCreatedBy()), row.getCreatedAt());
    }
}
