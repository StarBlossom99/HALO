package com.safeshift.server.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
                "test-secret-key-0123456789-0123456789", Duration.ofMinutes(30), Duration.ofDays(14),
                Duration.ofMinutes(30));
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

    // 웹 로그아웃은 그 세션의 토큰 계열만 지우고, 폰 세션(다른 계열)과 FCM 토큰은 건드리지 않는다.
    @Test
    void sessionLogoutDeletesOnlyThatFamilyAndKeepsFcm() {
        TokenResponse response = authService.login("tester", "right");
        ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
        verify(tokens).save(saved.capture());
        given(tokens.findByTokenHash(saved.getValue().getTokenHash())).willReturn(Optional.of(saved.getValue()));

        authService.logoutSession(7L, response.refreshToken());

        verify(tokens).deleteFamily(7L, saved.getValue().getFamilyId());
        verify(tokens, never()).delete(any());
        verify(tokens, never()).deleteAllOfUser(any());
        verify(users, never()).findById(7L);
    }

    // 로그인할 때마다 새 계열을 만들어, 폰과 웹(같은 관리자)의 세션이 서로 다른 계열이 된다.
    @Test
    void eachLoginStartsANewFamily() {
        authService.login("tester", "right");
        authService.login("tester", "right");

        ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
        verify(tokens, times(2)).save(saved.capture());
        assertThat(saved.getAllValues().get(0).getFamilyId()).isNotBlank()
                .isNotEqualTo(saved.getAllValues().get(1).getFamilyId());
    }

    // 리뷰 재현: A로 갱신해 B를 받은 뒤(A는 30분 유예) B로 로그아웃하면 A도 같은 계열이라 함께 지워진다.
    @Test
    void refreshedTokenKeepsTheFamilySoLogoutEndsTheGraceToken() {
        RefreshToken tokenA = new RefreshToken(7L, "hash-a", Instant.now().plus(Duration.ofDays(14)), "family-a");
        given(tokens.findByTokenHash(anyString())).willReturn(Optional.of(tokenA));

        TokenResponse withB = authService.refresh("a");

        ArgumentCaptor<RefreshToken> saved = ArgumentCaptor.forClass(RefreshToken.class);
        verify(tokens).save(saved.capture());
        RefreshToken tokenB = saved.getValue();
        assertThat(tokenB.getFamilyId()).isEqualTo("family-a");

        given(tokens.findByTokenHash(tokenB.getTokenHash())).willReturn(Optional.of(tokenB));
        authService.logoutSession(7L, withB.refreshToken());
        verify(tokens).deleteFamily(7L, "family-a");
    }

    // 다른 계정의 refresh 토큰이나 없는 토큰으로는 아무것도 지우지 않는다.
    @Test
    void sessionLogoutIgnoresOtherUsersAndUnknownTokens() {
        RefreshToken others = new RefreshToken(8L, "h", Instant.now().plusSeconds(60), "family");
        given(tokens.findByTokenHash(anyString())).willReturn(Optional.of(others));
        authService.logoutSession(7L, "someone-elses");

        given(tokens.findByTokenHash(anyString())).willReturn(Optional.empty());
        authService.logoutSession(7L, "unknown");

        verify(tokens, never()).deleteFamily(any(), any());
    }

    @Test
    void wrongPasswordAndUnknownIdFailTheSameWay() {
        assertUnauthorized(() -> authService.login("tester", "wrong"));
        assertUnauthorized(() -> authService.login("nobody", "right"));
        verify(tokens, never()).save(any());
    }

    @Test
    void refreshIssuesNewTokenAndEndsTheOldOneAfterTheGrace() {
        given(tokens.findByTokenHash(anyString()))
                .willReturn(Optional.of(new RefreshToken(7L, "hash", Instant.now().plus(Duration.ofDays(14)), "family")));
        Instant before = Instant.now();

        TokenResponse response = authService.refresh("old");

        assertThat(response.refreshToken()).isNotEqualTo("old");
        // 옛 토큰은 지우지 않고 30분 뒤에 만료되게 앞당긴다.
        ArgumentCaptor<Instant> latest = ArgumentCaptor.forClass(Instant.class);
        verify(tokens).expireNoLaterThan(anyString(), latest.capture());
        assertThat(latest.getValue()).isBetween(before.plus(Duration.ofMinutes(30)), Instant.now().plus(Duration.ofMinutes(30)));
        verify(tokens, never()).deleteAllOfUser(any());
        verify(tokens).save(any());
    }

    // 갱신 응답이 폰에 못 가서 폰이 같은 토큰을 다시 보낸 경우. 유예 시간 안이면 새 토큰을 한 번 더 준다.
    @Test
    void sameTokenWithinTheGraceStillWorks() {
        given(tokens.findByTokenHash(anyString()))
                .willReturn(Optional.of(new RefreshToken(7L, "hash", Instant.now().plus(Duration.ofMinutes(20)), "family")));

        TokenResponse first = authService.refresh("old");
        TokenResponse second = authService.refresh("old");

        assertThat(second.refreshToken()).isNotEqualTo(first.refreshToken());
        verify(tokens, times(2)).save(any());
    }

    @Test
    void unknownRefreshTokenIsRejected() {
        given(tokens.findByTokenHash(anyString())).willReturn(Optional.empty());

        assertUnauthorized(() -> authService.refresh("old"));
    }

    @Test
    void expiredRefreshTokenIsRejected() {
        given(tokens.findByTokenHash(anyString()))
                .willReturn(Optional.of(new RefreshToken(7L, "hash", Instant.now().minusSeconds(1), "family")));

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

    @Test
    void graceMustBeShorterThanTheRefreshLifetime() {
        assertThatThrownBy(() -> new JwtProperties(
                "test-secret-key-0123456789-0123456789", Duration.ofMinutes(30), Duration.ofDays(14), Duration.ofDays(14)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new JwtProperties(
                "test-secret-key-0123456789-0123456789", Duration.ofMinutes(30), Duration.ofDays(14), Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
