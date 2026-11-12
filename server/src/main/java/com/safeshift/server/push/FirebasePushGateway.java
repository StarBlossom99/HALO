package com.safeshift.server.push;

import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.BatchResponse;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.google.firebase.messaging.SendResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Firebase Admin SDK로 FCM 데이터 메시지를 보낸다(8단계). [PushConfig]가 서비스 계정 키가 있을 때만 만든다.
 *
 * 알림(notification) 항목 없이 데이터만 보내고 폰 네이티브 `FirebaseMessagingService`가 받아 직접 알림을 띄운다.
 * 데이터 메시지는 앱이 꺼져 있어도 같은 서비스로 와서, 진동·채널(일반·긴급)·10단계 워치 전달을 한 곳에서 정할 수 있다.
 * 고우선(HIGH)이어야 도즈 상태의 폰을 깨운다. 받은 뒤 알림을 띄우지 않으면 FCM이 우선순위를 낮출 수 있으므로 폰은 항상 띄운다.
 */
public class FirebasePushGateway implements PushGateway {

    // 알림을 받지 못한 폰에 FCM이 보관하는 시간. 1시간 넘게 꺼져 있던 폰에 옛 알림이 한꺼번에 울리지 않게 한다.
    // 놓친 알림은 앱을 열면 알림 목록으로 본다.
    private static final Duration TTL = Duration.ofHours(1);

    // FCM 한 번 호출에 넣을 수 있는 메시지 수(sendEach 제한).
    private static final int MAX_TOKENS_PER_CALL = 500;

    private final FirebaseMessaging messaging;

    public FirebasePushGateway(FirebaseMessaging messaging) {
        this.messaging = messaging;
    }

    /**
     * firebase-admin 9.11.0은 등록 토큰(setToken) 대신 Firebase 설치 ID(setFid)로 보내는 방식을 새로 두고 setToken을
     * 지원 중단으로 표시했다. Android 앱이 받는 값은 여전히 등록 토큰(FirebaseMessaging.getToken)이고 FCM v1 API도 토큰을
     * 받으므로 토큰 방식을 쓴다(2026-11-11). FID 방식으로 옮길지는 SDK가 토큰 방식을 없앨 때 다시 본다.
     */
    @SuppressWarnings("deprecation")
    @Override
    public List<SendResult> send(List<String> tokens, Map<String, String> data) {
        List<SendResult> results = new ArrayList<>(tokens.size());
        AndroidConfig android = AndroidConfig.builder()
                .setPriority(AndroidConfig.Priority.HIGH)
                .setTtl(TTL.toMillis())
                .build();
        for (int from = 0; from < tokens.size(); from += MAX_TOKENS_PER_CALL) {
            List<String> chunk = tokens.subList(from, Math.min(tokens.size(), from + MAX_TOKENS_PER_CALL));
            // 토큰마다 같은 내용의 메시지를 만든다(여러 토큰을 한 메시지에 담는 MulticastMessage 방식은 지원 중단).
            List<Message> messages = chunk.stream()
                    .map(token -> Message.builder().setToken(token).putAllData(data).setAndroidConfig(android).build())
                    .toList();
            try {
                BatchResponse response = messaging.sendEach(messages);
                for (SendResponse each : response.getResponses()) {
                    results.add(toResult(each));
                }
            } catch (FirebaseMessagingException e) {
                // 묶음 전체가 실패(인증·네트워크 등)하면 토큰 탓이 아니므로 지우지 않는다.
                for (int i = 0; i < chunk.size(); i++) {
                    results.add(new SendResult(false, false, e.getMessage()));
                }
            }
        }
        return results;
    }

    /**
     * 토큰 하나의 응답을 결과로 바꾼다. 등록이 풀렸거나(UNREGISTERED) 다른 프로젝트의 토큰(SENDER_ID_MISMATCH)일 때만 지울
     * 대상으로 표시한다. INVALID_ARGUMENT는 토큰뿐 아니라 메시지 내용(예약된 키, 크기 초과 등) 문제에서도 나와, 그때 지우면
     * 관리자 토큰이 한꺼번에 사라지고 앱을 다시 열 때까지 알림이 가지 않으므로 지우지 않는다(PR #61 리뷰 1).
     */
    private static SendResult toResult(SendResponse response) {
        if (response.isSuccessful()) {
            return new SendResult(true, false, null);
        }
        FirebaseMessagingException e = response.getException();
        MessagingErrorCode code = e == null ? null : e.getMessagingErrorCode();
        boolean invalid = code == MessagingErrorCode.UNREGISTERED || code == MessagingErrorCode.SENDER_ID_MISMATCH;
        return new SendResult(false, invalid, e == null ? "unknown" : code + " " + e.getMessage());
    }
}
