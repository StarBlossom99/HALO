package com.safeshift.server.push;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.ServiceAccountCredentials;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.FirebaseMessaging;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * 푸시 설정(8단계). FCM 발송은 커밋 뒤 별도 스레드에서 하므로 비동기를 켠다.
 *
 * Firebase 서비스 계정 키 경로는 `.env`·`.env.shared`의 `FIREBASE_CREDENTIALS`로 받는다(저장소 밖 `safe_shift_secret/`,
 * docs/setup.md 4절 "Firebase"). 값이 비어 있으면 [PushGateway] 빈을 만들지 않아 푸시만 꺼지고 서버는 켜진다.
 * 키가 없는 팀원도 7단계까지의 기능을 개발할 수 있게 하기 위해서다. 값이 있는데 파일을 읽지 못하면 시작을 멈춘다(잘못된 설정을 숨기지 않음).
 */
@Configuration
@EnableAsync
public class PushConfig {

    private static final Logger log = LoggerFactory.getLogger(PushConfig.class);

    /** 키 경로가 있을 때만 Firebase에 연결하고 발송 통로를 만든다. 키 내용은 로그에 남기지 않는다. */
    @Bean
    @ConditionalOnExpression("'${safeshift.firebase.credentials:}' != ''")
    public PushGateway pushGateway(@Value("${safeshift.firebase.credentials}") String credentialsPath)
            throws IOException {
        Path path = Path.of(credentialsPath);
        if (!Files.isReadable(path)) {
            throw new IllegalStateException("FIREBASE_CREDENTIALS 파일을 읽을 수 없습니다: " + path.toAbsolutePath()
                    + " (docs/setup.md 4절 \"Firebase\")");
        }
        FirebaseApp app;
        try (InputStream in = Files.newInputStream(path)) {
            GoogleCredentials credentials = GoogleCredentials.fromStream(in);
            FirebaseOptions.Builder builder = FirebaseOptions.builder().setCredentials(credentials);
            // 서비스 계정 키에 든 프로젝트 ID를 옵션에도 넣어 로그로 어느 프로젝트에 붙었는지 보이게 한다.
            if (credentials instanceof ServiceAccountCredentials account && account.getProjectId() != null) {
                builder.setProjectId(account.getProjectId());
            }
            FirebaseOptions options = builder.build();
            // 개발 중 재시작(devtools)에서 같은 이름의 앱이 이미 있을 수 있어 있으면 그대로 쓴다.
            app = FirebaseApp.getApps().stream().filter(a -> a.getName().equals(FirebaseApp.DEFAULT_APP_NAME))
                    .findFirst().orElseGet(() -> FirebaseApp.initializeApp(options));
        }
        log.info("FCM 발송을 켭니다(Firebase 프로젝트 {})", app.getOptions().getProjectId());
        return new FirebasePushGateway(FirebaseMessaging.getInstance(app));
    }
}
