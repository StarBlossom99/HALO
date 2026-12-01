package com.safeshift.server.user;

import java.time.Instant;

/**
 * GET /api/me 응답. 폰은 로그인 직후와 앱을 켤 때 이 값으로 첫 로그인 흐름(비밀번호 변경 → 동의 → 워치 등록)
 * 중 어디부터 보여 줄지 정한다. [watchNodeId]는 등록 전이면 null이다.
 * 7단계부터 [birthYear](없으면 null)와, 관리자의 담당 구역 [managedZoneId]·[managedZoneName](없으면 null)을 더한다(V6).
 * 14단계 개인정보 화면에서 [consentAgreedAt](마지막 동의 시각, 동의한 적 없으면 null)을 더한다. 철회해도 지우지 않는다.
 */
public record MeResponse(String name, String employeeNo, boolean mustChangePassword, boolean consentAgreed,
        String watchNodeId, Integer birthYear, Long managedZoneId, String managedZoneName,
        Instant consentAgreedAt) {
}
