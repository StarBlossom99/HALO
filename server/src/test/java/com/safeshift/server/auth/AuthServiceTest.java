package com.safeshift.server.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.safeshift.server.auth.AuthDtos.TokenResponse;
import com.safeshift.server.common.ApiException;
import com.safeshift.server.user.Role;
import com.safeshift.server.user.User;
import com.safeshift.server.user.UserRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/** 비밀번호 확인과 refresh 토큰 회전 규칙을 저장소 없이 검사한다. */
class AuthServiceTest {

    // 테스트가 느려지지 않도록 가장 낮은 bcrypt 강도를 쓴다.
    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder(4);
    private final UserRepository users = mock(UserRepository.class);
    private final RefreshTokenRepository tokens = mock(RefreshTokenRepository.class);
    private final AccessTokenService accessTokens = mock(AccessTokenService.class);
    private AuthService authService;

    @BeforeEach
    void setUp() {
        JwtProperties properties = new JwtProperties(
                "test-secret-key-0123456789-0123456789", Duration.ofMinutes(30), Duration.ofDays(14));
        authService = new AuthService(users, tokens, accessTokens, passwordEncoder, properties);
        User user = new User(7L, "E7", "시험", "tester", passwordEncoder.encode("right"), Role.WORKER);
        given(accessTokens.issue(user)).willReturn("access");
        given(users.findByLoginId("tester")).willReturn(Optional.of(user));
        given(users.findById(7L)).willReturn(Optional.of(user));
    }

    /** [action]이 401 ApiException으로 끝나는지 확인한다. */
    private void assertUnauthorized(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
    }

    @Test
    void loginReturnsTokensAndStoresOnlyTheHash() {
        TokenResponse response = authService.login("tester", "right");

        assertThat(response.accessToken()).isEqualTo("access");
        assertThat(response.role()).isEqualTo(Role.WORKER);
        ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
        verify(tokens).save(saved.capture());
        assertThat(saved.getValue().getTokenHash()).hasSize(64).isNotEqualTo(response.refreshToken());
    }

    @Test
    void wrongPasswordAndUnknownIdFailTheSameWay() {
        assertUnauthorized(() -> authService.login("tester", "wrong"));
        assertUnauthorized(() -> authService.login("nobody", "right"));
        verify(tokens, never()).save(any());
    }

    @Test
    void refreshConsumesTheOldTokenAndIssuesNewOne() {
        given(tokens.findByTokenHash(anyString()))
                .willReturn(Optional.of(new RefreshToken(7L, "hash", Instant.now().plusSeconds(60))));
        given(tokens.consume(anyString())).willReturn(1);

        TokenResponse response = authService.refresh("old");

        assertThat(response.refreshToken()).isNotEqualTo("old");
        verify(tokens).consume(anyString());
        verify(tokens).save(any());
    }

    @Test
    void unknownRefreshTokenIsRejected() {
        given(tokens.findByTokenHash(anyString())).willReturn(Optional.empty());

        assertUnauthorized(() -> authService.refresh("old"));
    }

    @Test
    void expiredRefreshTokenIsRejected() {
        given(tokens.findByTokenHash(anyString()))
                .willReturn(Optional.of(new RefreshToken(7L, "hash", Instant.now().minusSeconds(1))));

        assertUnauthorized(() -> authService.refresh("old"));
        verify(tokens, never()).save(any());
    }

    /** [action]이 400 ApiException으로 끝나는지 확인한다. */
    private void assertBadRequest(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void changePasswordStoresNewHashAndFinishesFirstLogin() {
        User user = users.findById(7L).orElseThrow();

        authService.changePassword(7L, "right", "newpass12");

        assertThat(passwordEncoder.matches("newpass12", user.getPasswordHash())).isTrue();
        assertThat(user.isMustChangePassword()).isFalse();
    }

    @Test
    void changePasswordChecksCurrentPasswordAndRules() {
        assertBadRequest(() -> authService.changePassword(7L, "wrong", "newpass12"));
        // 8자 미만, 숫자 없음, 영문 없음은 모두 거절한다.
        assertBadRequest(() -> authService.changePassword(7L, "right", "abc1234"));
        assertBadRequest(() -> authService.changePassword(7L, "right", "abcdefgh"));
        assertBadRequest(() -> authService.changePassword(7L, "right", "12345678"));
        assertThat(users.findById(7L).orElseThrow().isMustChangePassword()).isTrue();
    }

    @Test
    void newPasswordMustDifferFromCurrent() {
        User user = new User(8L, "E8", "시험", "same", passwordEncoder.encode("samepass1"), Role.WORKER);
        given(users.findById(8L)).willReturn(Optional.of(user));

        assertBadRequest(() -> authService.changePassword(8L, "samepass1", "samepass1"));
    }

    // 동시에 들어온 두 요청 중 늦은 쪽은 찾기에는 성공해도 지우기에서 0이 나온다.
    @Test
    void refreshTokenAlreadyConsumedByAnotherRequestIsRejected() {
        given(tokens.findByTokenHash(anyString()))
                .willReturn(Optional.of(new RefreshToken(7L, "hash", Instant.now().plusSeconds(60))));
        given(tokens.consume(anyString())).willReturn(0);

        assertUnauthorized(() -> authService.refresh("old"));
        verify(tokens, never()).save(any());
    }
}
