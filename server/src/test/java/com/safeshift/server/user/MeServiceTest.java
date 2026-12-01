package com.safeshift.server.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.safeshift.server.zone.ZoneRepository;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** FCM 토큰 등록·삭제(8단계)를 검사한다. 토큰이 엉뚱한 계정에 남으면 작업자로 바꾼 폰에 관리자 알림이 간다. */
class MeServiceTest {

    private final UserRepository users = mock(UserRepository.class);
    private final MeService service = new MeService(users, mock(ZoneRepository.class));

    @Test
    void registerMovesTokenToThisAccountAndClearRemovesIt() {
        User manager = new User(9L, "M0001", "관리자", "manager01", "hash", Role.MANAGER);
        given(users.findById(9L)).willReturn(Optional.of(manager));

        service.registerFcmToken(9L, "tok-1");

        assertThat(manager.getFcmToken()).isEqualTo("tok-1");
        // 같은 폰으로 앞서 로그인했던 다른 계정의 같은 토큰은 지운다.
        verify(users).clearFcmTokenOfOthers("tok-1", 9L);

        service.clearFcmToken(9L);
        assertThat(manager.getFcmToken()).isNull();
    }

    /** 개인정보 화면(14단계)의 동의 시각. 철회해도 마지막 동의 시각은 그대로 보낸다(동의 여부는 consentAgreed로 본다). */
    @Test
    void meCarriesLastConsentTimeEvenAfterWithdraw() {
        User worker = new User(3L, "W0001", "작업자", "worker01", "hash", Role.WORKER);
        given(users.findById(3L)).willReturn(Optional.of(worker));
        assertThat(service.getMe(3L).consentAgreedAt()).isNull();

        Instant at = Instant.parse("2026-11-03T01:00:00Z");
        worker.agreeConsent(at);
        assertThat(service.getMe(3L).consentAgreedAt()).isEqualTo(at);

        worker.withdrawConsent();
        MeResponse me = service.getMe(3L);
        assertThat(me.consentAgreed()).isFalse();
        assertThat(me.consentAgreedAt()).isEqualTo(at);
    }
}
