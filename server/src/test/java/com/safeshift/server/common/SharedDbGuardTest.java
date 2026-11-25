package com.safeshift.server.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** 접속 주소별로 공용 DB 판정과 bootRunShared 승인 표시, prod 프로필 예외를 확인한다. */
class SharedDbGuardTest {

    private static final String PARAMS = "/safeshift?serverTimezone=Asia/Seoul";
    private static final String REMOTE = "jdbc:mysql://db.example.com:3306" + PARAMS;
    private static final Set<String> NONE = Set.of();

    @Test
    void localAddressesAreAllowed() {
        assertThat(SharedDbGuard.violation("jdbc:mysql://localhost:3307" + PARAMS, false, NONE)).isNull();
        assertThat(SharedDbGuard.violation("jdbc:mysql://127.0.0.1:3306" + PARAMS, false, NONE)).isNull();
        assertThat(SharedDbGuard.violation("jdbc:mysql://[::1]:3306" + PARAMS, false, NONE)).isNull();
        assertThat(SharedDbGuard.violation("jdbc:mysql://LOCALHOST" + PARAMS, false, NONE)).isNull();
    }

    @Test
    void remoteAddressNeedsBootRunShared() {
        assertThat(SharedDbGuard.violation("jdbc:mysql://db.example.com:3306" + PARAMS, false, NONE))
                .contains("bootRunShared");
        assertThat(SharedDbGuard.violation("jdbc:mysql://192.168.0.10:3306" + PARAMS, false, NONE))
                .contains("bootRunShared");
        assertThat(SharedDbGuard.violation("jdbc:mysql://db.example.com:3306" + PARAMS, true, NONE)).isNull();
    }

    @Test
    void missingUrlIsLeftToSpring() {
        assertThat(SharedDbGuard.violation(null, false, NONE)).isNull();
    }

    @Test
    void prodProfileMayUseRemoteDb() {
        assertThat(SharedDbGuard.violation(REMOTE, false, Set.of("prod"))).isNull();
        assertThat(SharedDbGuard.violation("jdbc:mysql://localhost:3306" + PARAMS, false, Set.of("prod"))).isNull();
    }

    @Test
    void prodWithDevProfilesIsRejected() {
        // local은 저장소에 공개된 개발용 JWT 키를 쓰므로, 주소나 bootRunShared 승인과 상관없이 막는다.
        assertThat(SharedDbGuard.violation(REMOTE, false, Set.of("prod", "local"))).contains("prod 프로필");
        assertThat(SharedDbGuard.violation(REMOTE, true, Set.of("local", "shared", "prod"))).contains("prod 프로필");
        assertThat(SharedDbGuard.violation("jdbc:mysql://localhost:3306" + PARAMS, false, Set.of("local", "prod")))
                .contains("prod 프로필");
        assertThat(SharedDbGuard.violation(null, false, Set.of("prod", "shared"))).contains("prod 프로필");
    }

    @Test
    void otherProfilesDoNotUnlockRemoteDb() {
        assertThat(SharedDbGuard.violation(REMOTE, false, Set.of("local"))).contains("bootRunShared");
        assertThat(SharedDbGuard.violation(REMOTE, false, Set.of("production"))).contains("bootRunShared");
    }
}
