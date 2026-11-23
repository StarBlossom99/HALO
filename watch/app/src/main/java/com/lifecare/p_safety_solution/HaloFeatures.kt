package com.lifecare.p_safety_solution

import android.content.Context
import android.content.pm.ApplicationInfo

/**
 * HALO 워치 시안 중 아직 실제로 켜지 않은 기능의 스위치.
 *
 * 화면은 시안대로 모두 만들어 두었지만, 아래 기능은 워치↔폰 새 메시지 경로(팀 공지 뒤)나 13단계 판정이 있어야 제대로
 * 동작한다. 경로를 붙이기 전에 켜면 누를 수는 있는데 아무 일도 일어나지 않는 버튼(예: 워치 SOS)이 생겨 위험하므로 꺼 둔다.
 * 꺼진 화면은 디버그 빌드의 '화면 미리보기'([HaloPreviewActivity])에서 예시 값으로 볼 수 있다.
 */
object HaloFeatures {
    /** 홈의 작업자 상태 알약('정상'). 폰 → 워치 상태 경로가 필요하다. '근무 전'은 워치 시간표로 알아 이 스위치와 상관없이 뜬다. */
    const val STATUS_PILL = false

    /**
     * 홈의 주황 '확인 필요'(10초 확인 뒤 관리자에게 알린 다음, 추가 시안). 관리자가 확인했는지를 워치가 알아야 끌 수 있어
     * 폰 → 워치 관리자 확인 경로가 필요하다(2026-11-19 앱 파트 결정, 담당 허재석: 경로가 생길 때까지 꺼 둠).
     */
    const val CHECK_PENDING = false

    /**
     * 작업자 '내 몸의 신호' 쪽. 워치가 가진 값(삼성 심박·IBI, 피부 온도, SpO2, [WatchSignals])으로 보인다(2026-11-19 앱 파트 결정, 담당 허재석).
     * 폰이 계산한 심박·박동 간격을 보이려면 폰 → 워치 값 경로가 필요하다.
     */
    const val SIGNALS_PAGE = true

    /** 작업자 워치 SOS 쪽. 워치 → 폰 SOS 요청과 폰 → 워치 진행 단계 경로(SOS 2차, [WatchSos])를 붙여 2026-11-23 켰다. */
    const val WATCH_SOS = true

    /** 10초 화면의 '도움이 필요해요'(누르면 기다리지 않고 바로 관리자에게). 워치 → 폰 '바로 보내기' 경로가 필요하다. */
    const val HELP_BUTTON = false

    /** 관리자 홈의 '확인 필요 N명'과 알림 목록 쪽. 폰 → 워치 미확인 건수·목록 경로가 필요하다. */
    const val MANAGER_LIST = false

    /** 디버그 빌드인지. 화면 미리보기 메뉴는 디버그 빌드에서만 보인다. */
    fun isDebuggable(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
}
