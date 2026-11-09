package com.safeshift.server.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** 접속 주소별로 공용 DB 판정과 bootRunShared 승인 표시를 확인한다. */
class SharedDbGuardTest {

    private static final String PARAMS = "/safeshift?serverTimezone=Asia/Seoul";

    @Test
    void localAddressesAreAllowed() {
        assertThat(SharedDbGuard.violation("jdbc:mysql://localhost:3307" + PARAMS, false)).isNull();
        assertThat(SharedDbGuard.violation("jdbc:mysql://127.0.0.1:3306" + PARAMS, false)).isNull();
        assertThat(SharedDbGuard.violation("jdbc:mysql://[::1]:3306" + PARAMS, false)).isNull();
        assertThat(SharedDbGuard.violation("jdbc:mysql://LOCALHOST" + PARAMS, false)).isNull();
    }

    @Test
    void remoteAddressNeedsBootRunShared() {
        assertThat(SharedDbGuard.violation("jdbc:mysql://db.example.com:3306" + PARAMS, false))
                .contains("bootRunShared");
        assertThat(SharedDbGuard.violation("jdbc:mysql://192.168.0.10:3306" + PARAMS, false))
                .contains("bootRunShared");
        assertThat(SharedDbGuard.violation("jdbc:mysql://db.example.com:3306" + PARAMS, true)).isNull();
    }

    @Test
    void missingUrlIsLeftToSpring() {
        assertThat(SharedDbGuard.violation(null, false)).isNull();
    }
}
