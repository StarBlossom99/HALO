package com.safeshift.server.push;

/**
 * 미확인 재알림(14단계)을 보내라는 이벤트. [AlertRepushService]가 알림 행에 회차를 남긴 트랜잭션이 커밋된 뒤
 * [AlertPushService]가 받아 모든 관리자에게 다시 푸시한다.
 *
 * @param alertId 다시 보낼 알림 번호
 * @param repeat 재알림 회차(1부터). 푸시의 `repeat` 키로 간다
 */
public record AlertRepushEvent(Long alertId, int repeat) {
}
