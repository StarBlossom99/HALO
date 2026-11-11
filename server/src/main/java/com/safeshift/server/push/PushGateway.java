package com.safeshift.server.push;

import java.util.List;
import java.util.Map;

/**
 * 폰으로 푸시를 보내는 통로(8단계). 실제로는 Firebase Admin SDK([FirebasePushGateway])가 하고, 단위 테스트에서는 가짜로 바꾼다.
 * 서비스 계정 키가 없으면 이 빈이 없고, 푸시 서비스는 보내지 않고 로그만 남긴다(키가 없는 팀원도 서버를 켤 수 있게).
 */
public interface PushGateway {

    /**
     * [tokens] 각각에 데이터 메시지 [data]를 고우선으로 보낸다. 결과는 토큰 순서와 같다.
     * 알림 표시는 폰 네이티브가 데이터로 직접 띄운다(앱이 꺼져 있어도 같은 경로, docs/step-plan.md 8단계).
     */
    List<SendResult> send(List<String> tokens, Map<String, String> data);

    /**
     * 토큰 하나의 발송 결과.
     *
     * @param success 보냈는지
     * @param tokenInvalid 토큰이 더는 쓸 수 없는지(앱 삭제·토큰 삭제·잘못된 값). 참이면 서버가 그 토큰을 지운다
     * @param error 실패 이유(로그용). 성공이면 null이다
     */
    record SendResult(boolean success, boolean tokenInvalid, String error) {
    }
}
