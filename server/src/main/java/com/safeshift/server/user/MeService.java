package com.safeshift.server.user;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.zone.Zone;
import com.safeshift.server.zone.ZoneRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 로그인한 사람의 정보를 모은다. */
@Service
public class MeService {

    private final UserRepository userRepository;
    private final ZoneRepository zoneRepository;

    public MeService(UserRepository userRepository, ZoneRepository zoneRepository) {
        this.userRepository = userRepository;
        this.zoneRepository = zoneRepository;
    }

    /** [userId] 계정의 이름, 사번, 첫 로그인 상태, 등록 워치, 출생연도, 담당 구역, 마지막 동의 시각을 돌려준다. */
    public MeResponse getMe(long userId) {
        User user = find(userId);
        // 담당 구역이 꺼졌어도 이름은 그대로 보낸다. '사용 안 함' 표시는 관리자 화면이 구역 목록으로 정한다.
        String zoneName = user.getManagedZoneId() == null ? null
                : zoneRepository.findById(user.getManagedZoneId()).map(Zone::getName).orElse(null);
        return new MeResponse(user.getName(), user.getEmployeeNo(), user.isMustChangePassword(),
                user.isConsentAgreed(), user.getWatchNodeId(), user.getBirthYear(), user.getManagedZoneId(),
                zoneName, user.getConsentAgreedAt());
    }

    /**
     * [userId] 계정 폰의 FCM 토큰을 [token]으로 등록한다(8단계). 로그인할 때와 토큰이 바뀔 때 폰이 부른다.
     * 같은 토큰을 가진 다른 계정의 값은 지운다(한 폰에서 계정을 바꾼 경우).
     */
    @Transactional
    public void registerFcmToken(long userId, String token) {
        User user = find(userId);
        userRepository.clearFcmTokenOfOthers(token, userId);
        user.updateFcmToken(token);
    }

    /** [userId] 계정의 FCM 토큰을 지운다. 폰이 로그아웃 직전에 부르고, 서버 로그아웃도 같이 지운다. */
    @Transactional
    public void clearFcmToken(long userId) {
        find(userId).updateFcmToken(null);
    }

    /** [userId] 계정을 찾는다. 토큰은 유효한데 계정이 지워졌으면 401이다. */
    public User find(long userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "계정을 찾을 수 없습니다"));
    }

    /** 계정 행을 잠그고 읽는다. 없으면 401이다. 동의 철회가 작업자 상태 행보다 먼저 잡는다(이슈 #150). */
    public User findForUpdate(long userId) {
        return userRepository.findForUpdate(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "계정을 찾을 수 없습니다"));
    }
}
