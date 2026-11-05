package com.safeshift.server.user;

import com.safeshift.server.common.ApiException;
import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

/** 로그인한 사람의 정보와 구역을 모은다. */
@Service
public class MeService {

    // 근무일은 현장 시간대로 정한다. 서버 시간대가 달라도 날짜가 밀리지 않게 한다.
    private static final ZoneId SITE_ZONE = ZoneId.of("Asia/Seoul");

    private static final RowMapper<MeResponse.Zone> ZONE_ROW =
            (rs, rowNum) -> new MeResponse.Zone(rs.getLong("id"), rs.getString("name"));

    private final UserRepository userRepository;
    private final JdbcTemplate jdbcTemplate;

    public MeService(UserRepository userRepository, JdbcTemplate jdbcTemplate) {
        this.userRepository = userRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    /** [userId] 계정의 이름, 사번, 구역을 돌려준다. 토큰은 유효한데 계정이 지워졌으면 401이다. */
    public MeResponse getMe(long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "계정을 찾을 수 없습니다"));
        List<MeResponse.Zone> zones = user.getRole() == Role.MANAGER ? managerZones(userId) : workerZone(userId);
        return new MeResponse(user.getName(), user.getEmployeeNo(), zones);
    }

    /** 관리자가 담당하는 구역 전체. */
    private List<MeResponse.Zone> managerZones(long managerId) {
        return jdbcTemplate.query("""
                SELECT z.id, z.name
                FROM manager_zones mz
                JOIN zones z ON z.id = mz.zone_id
                WHERE mz.manager_id = ?
                ORDER BY z.id
                """, ZONE_ROW, managerId);
    }

    /** 작업자의 오늘 근무 구역. 오늘 근무가 없으면 가장 최근 근무의 구역이다. */
    private List<MeResponse.Zone> workerZone(long workerId) {
        return jdbcTemplate.query("""
                SELECT z.id, z.name
                FROM work_shifts s
                JOIN zones z ON z.id = s.zone_id
                WHERE s.worker_id = ? AND s.work_date <= ?
                ORDER BY s.work_date DESC, s.planned_start DESC
                LIMIT 1
                """, ZONE_ROW, workerId, Date.valueOf(LocalDate.now(SITE_ZONE)));
    }
}
