package com.safeshift.server.status;

/**
 * 새 알림 기록이 저장됐다는 이벤트(8단계). 작업자 상태 보고 트랜잭션이 커밋된 뒤 푸시 서비스가 받아 관리자에게 FCM을 보낸다.
 * 보고 트랜잭션 안에서 바로 보내지 않는 것은 FCM이 느리거나 실패해도 작업자 보고 응답이 늦어지거나 되돌려지지 않게 하기 위해서다.
 *
 * @param alertId 저장된 알림 번호
 */
public record AlertCreatedEvent(Long alertId) {
}
