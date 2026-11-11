package com.safeshift.server.user;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.zone.Zone;
import com.safeshift.server.zone.ZoneRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** 로그인한 사람의 정보를 모은다. */
@Service
public class MeService {

    private final UserRepository userRepository;
    private final ZoneRepository zoneRepository;

    public MeService(UserRepository userRepository, ZoneRepository zoneRepository) {
        this.userRepository = userRepository;
        this.zoneRepository = zoneRepository;
    }

    /** [userId] 계정의 이름, 사번, 첫 로그인 상태, 등록 워치, 출생연도, 담당 구역을 돌려준다. */
    public MeResponse getMe(long userId) {
        User user = find(userId);
        // 담당 구역이 꺼졌어도 이름은 그대로 보낸다. '사용 안 함' 표시는 관리자 화면이 구역 목록으로 정한다.
        String zoneName = user.getManagedZoneId() == null ? null
                : zoneRepository.findById(user.getManagedZoneId()).map(Zone::getName).orElse(null);
        return new MeResponse(user.getName(), user.getEmployeeNo(), user.isMustChangePassword(),
                user.isConsentAgreed(), user.getWatchNodeId(), user.getBirthYear(), user.getManagedZoneId(),
                zoneName);
    }

    /** [userId] 계정을 찾는다. 토큰은 유효한데 계정이 지워졌으면 401이다. */
    public User find(long userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "계정을 찾을 수 없습니다"));
    }
}
