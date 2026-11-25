package com.safeshift.server.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** 접속 주소별로 공용 DB 판정과 bootRunShared 승인 표시, prod 프로필 조건을 확인한다. */
class SharedDbGuardTest {

    private static final String PARAMS = "/safeshift?serverTimezone=Asia/Seoul";
    private static final String REMOTE = "jdbc:mysql://db.example.com:3306" + PARAMS;
    private static final String REMOTE_TLS = REMOTE + "&characterEncoding=UTF-8&sslMode=REQUIRED";
    private static final Set<String> NONE = Set.of();
    private static final Set<String> PROD = Set.of("prod");

    /** prod가 아닌 경우: 주소와 bootRunShared 승인만 본다. */
    private static String dev(String url, boolean approved) {
        return SharedDbGuard.violation(url, approved, NONE, false, false);
    }

    /** VM에서 .env 없이 켠 prod. */
    private static String vm(String url) {
        return SharedDbGuard.violation(url, false, PROD, true, false);
    }

    @Test
    void localAddressesAreAllowed() {
        assertThat(dev("jdbc:mysql://localhost:3307" + PARAMS, false)).isNull();
        assertThat(dev("jdbc:mysql://127.0.0.1:3306" + PARAMS, false)).isNull();
        assertThat(dev("jdbc:mysql://[::1]:3306" + PARAMS, false)).isNull();
        assertThat(dev("jdbc:mysql://LOCALHOST" + PARAMS, false)).isNull();
    }

    @Test
    void remoteAddressNeedsBootRunShared() {
        assertThat(dev(REMOTE, false)).contains("bootRunShared");
        assertThat(dev("jdbc:mysql://192.168.0.10:3306" + PARAMS, false)).contains("bootRunShared");
        assertThat(dev(REMOTE, true)).isNull();
    }

    @Test
    void missingUrlIsLeftToSpring() {
        assertThat(dev(null, false)).isNull();
    }

    @Test
    void prodOnCloudVmMayUseRemoteDb() {
        assertThat(vm(REMOTE_TLS)).isNull();
        assertThat(vm("jdbc:mysql://localhost:3306" + PARAMS + "&sslMode=REQUIRED")).isNull();
        assertThat(vm(REMOTE + "&sslMode=verify_ca")).isNull();
    }

    @Test
    void prodNeedsCloudVmMarker() {
        // 팀원 PC의 IDE나 java -jar로 prod를 켜 최신 main 검사 없이 공용 DB에 붙지 못하게 한다(PR #169 리뷰).
        assertThat(SharedDbGuard.violation(REMOTE_TLS, false, PROD, false, false)).contains("systemd");
        // bootRunShared 승인 표시가 있어도 prod 조건은 따로 본다.
        assertThat(SharedDbGuard.violation(REMOTE_TLS, true, PROD, false, false)).contains("systemd");
    }

    @Test
    void prodWithDevProfilesIsRejected() {
        // local은 저장소에 공개된 개발용 JWT 키를 쓰므로, 주소나 승인 표시와 상관없이 막는다.
        assertThat(SharedDbGuard.violation(REMOTE_TLS, false, Set.of("prod", "local"), true, false))
                .contains("prod 프로필은 local");
        assertThat(SharedDbGuard.violation(REMOTE_TLS, true, Set.of("local", "shared", "prod"), true, false))
                .contains("prod 프로필은 local");
        assertThat(SharedDbGuard.violation(null, false, Set.of("prod", "shared"), true, false))
                .contains("prod 프로필은 local");
    }

    @Test
    void prodRejectsEnvFile() {
        // .env가 있으면 빠진 환경 변수가 그 파일 값으로 조용히 채워진다.
        assertThat(SharedDbGuard.violation(REMOTE_TLS, false, PROD, true, true)).contains(".env");
    }

    @Test
    void prodRequiresTls() {
        // SPRING_DATASOURCE_URL이 prod 주소를 덮어써 sslMode가 빠지거나 약해지면 막는다.
        assertThat(vm(REMOTE)).contains("TLS");
        assertThat(vm(REMOTE + "&sslMode=PREFERRED")).contains("TLS");
        assertThat(vm(REMOTE + "&sslMode=DISABLED")).contains("TLS");
        assertThat(vm(REMOTE_TLS + "&sslMode=DISABLED")).contains("TLS");
        assertThat(vm(REMOTE + "&notsslMode=REQUIRED")).contains("TLS");
    }

    @Test
    void otherProfilesDoNotUnlockRemoteDb() {
        assertThat(SharedDbGuard.violation(REMOTE, false, Set.of("local"), true, false)).contains("bootRunShared");
        assertThat(SharedDbGuard.violation(REMOTE_TLS, false, Set.of("production"), true, false))
                .contains("bootRunShared");
    }
}
