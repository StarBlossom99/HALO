package com.safeshift.server.auth;

import com.safeshift.server.auth.AuthDtos.TokenResponse;
import com.safeshift.server.common.ApiException;
import com.safeshift.server.user.User;
import com.safeshift.server.user.UserRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 로그인, 토큰 갱신, 로그아웃을 처리한다. */
@Service
public class AuthService {

    // refresh 토큰 길이. 추측할 수 없도록 256비트 난수를 쓴다.
    private static final int REFRESH_TOKEN_BYTES = 32;

    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final AccessTokenService accessTokenService;
    private final PasswordEncoder passwordEncoder;
    private final JwtProperties properties;
    private final SecureRandom random = new SecureRandom();

    // 없는 아이디도 비밀번호 검사를 거치게 해서, 응답 시간으로 아이디 존재 여부를 알 수 없게 한다.
    private final String dummyPasswordHash;

    public AuthService(UserRepository userRepository, RefreshTokenRepository refreshTokenRepository,
            AccessTokenService accessTokenService, PasswordEncoder passwordEncoder, JwtProperties properties) {
        this.userRepository = userRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.accessTokenService = accessTokenService;
        this.passwordEncoder = passwordEncoder;
        this.properties = properties;
        this.dummyPasswordHash = passwordEncoder.encode("dummy-password");
    }

    /** 아이디와 비밀번호를 확인하고 토큰을 발급한다. 어느 쪽이 틀렸는지는 알려 주지 않는다. */
    @Transactional
    public TokenResponse login(String loginId, String password) {
        Optional<User> user = userRepository.findByLoginId(loginId);
        String hash = user.map(User::getPasswordHash).orElse(dummyPasswordHash);
        boolean matches = passwordEncoder.matches(password, hash);
        if (user.isEmpty() || !matches) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "아이디 또는 비밀번호가 올바르지 않습니다");
        }
        return issueTokens(user.get(), UUID.randomUUID().toString());
    }

    /**
     * refresh 토큰을 새것으로 바꾼다(회전). 쓴 토큰은 바로 지우지 않고 유예 시간(`JWT_REFRESH_GRACE`, 기본 30분)
     * 뒤에 만료되게 앞당긴다(2026-11-09).
     *
     * 갱신 응답이 폰에 도착하지 못하면 폰에는 방금 쓴 옛 토큰만 남는다. 바로 지우면 다음 갱신이 거절되어
     * 작업자가 로그아웃되고, 6단계부터는 그 작업자 상태가 서버에 올라오지 않는다. 유예 시간 안에 옛 토큰이 다시
     * 오면 새 토큰을 한 번 더 준다. 여러 번 써도 만료 시각은 처음 쓴 때 기준이라 늘어나지 않는다.
     * 새 토큰은 쓴 토큰의 계열(`family_id`)을 이어받아, 세션 로그아웃이 유예 중인 옛 토큰까지 함께 끝낼 수 있다.
     */
    @Transactional
    public TokenResponse refresh(String rawToken) {
        String hash = sha256(rawToken);
        RefreshToken token = refreshTokenRepository.findByTokenHash(hash).orElseThrow(this::invalidRefreshToken);
        Instant now = Instant.now();
        if (!token.getExpiresAt().isAfter(now)) {
            throw invalidRefreshToken();
        }
        refreshTokenRepository.expireNoLaterThan(hash, now.plus(properties.refreshGrace()));
        User user = userRepository.findById(token.getUserId()).orElseThrow(this::invalidRefreshToken);
        return issueTokens(user, token.getFamilyId());
    }

    /**
     * 현재 비밀번호를 확인하고 새 비밀번호로 바꾼다. 새 비밀번호가 규칙을 어기거나 현재와 같으면 400이다.
     * 바꾼 뒤에도 지금 로그인은 유지한다. 첫 로그인 흐름이 끊기지 않게 하기 위해서다.
     */
    @Transactional
    public void changePassword(long userId, String currentPassword, String newPassword) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "계정을 찾을 수 없습니다"));
        if (!passwordEncoder.matches(currentPassword, user.getPasswordHash())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "현재 비밀번호가 올바르지 않습니다");
        }
        String violation = PasswordPolicy.violation(newPassword);
        if (violation != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, violation);
        }
        if (newPassword.equals(currentPassword)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "현재 비밀번호와 다른 비밀번호를 입력해 주세요");
        }
        user.changePassword(passwordEncoder.encode(newPassword));
    }

    /** 계정의 refresh 토큰을 모두 지운다. access 토큰은 만료될 때까지 남는다. */
    @Transactional
    public void logout(long userId) {
        refreshTokenRepository.deleteAllOfUser(userId);
        // 로그아웃한 폰에 알림 푸시가 가지 않게 FCM 토큰도 지운다(8단계). access 토큰이 만료돼 이 API가 실패해도
        // 폰이 자기 FCM 토큰을 지우므로(deleteToken) 다음 발송에서 FCM이 등록 해제로 답하고 서버가 지운다.
        userRepository.findById(userId).ifPresent(user -> user.updateFcmToken(null));
    }

    /**
     * [rawToken] 세션 하나만 로그아웃한다(웹 대시보드, 2026-11-23). {@link #logout}은 계정의 모든 refresh 토큰과
     * FCM 토큰을 지워, 웹에서 쓰면 같은 관리자의 폰이 알림 푸시를 못 받고 30분 뒤 로그아웃된다. 그래서 웹은 이것을 쓴다.
     * 보낸 토큰 한 행이 아니라 그 계열(같은 로그인에서 회전으로 이어진 토큰) 전체를 지운다. 갱신에 쓴 토큰은 30분 유예로
     * 남아 있어, 한 행만 지우면 옛 토큰을 가진 탭이 로그아웃 뒤에도 새 토큰을 받을 수 있기 때문이다(PR #142 리뷰).
     * 다른 계정의 토큰이거나 이미 없는 토큰이면 아무것도 하지 않는다(두 번 눌러도 오류가 아니다).
     */
    @Transactional
    public void logoutSession(long userId, String rawToken) {
        refreshTokenRepository.findByTokenHash(sha256(rawToken))
                .filter(token -> token.getUserId() == userId)
                .ifPresent(token -> refreshTokenRepository.deleteFamily(userId, token.getFamilyId()));
    }

    /** 새 access·refresh 토큰을 만들고 refresh 토큰의 해시만 저장한다. [familyId]는 이 토큰이 속할 계열이다. */
    private TokenResponse issueTokens(User user, String familyId) {
        Instant now = Instant.now();
        refreshTokenRepository.deleteExpiredOfUser(user.getId(), now);
        byte[] bytes = new byte[REFRESH_TOKEN_BYTES];
        random.nextBytes(bytes);
        String rawRefreshToken = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        refreshTokenRepository.save(
                new RefreshToken(user.getId(), sha256(rawRefreshToken), now.plus(properties.refreshTtl()), familyId));
        return new TokenResponse(accessTokenService.issue(user), rawRefreshToken, user.getId(), user.getLoginId(),
                user.getName(), user.getRole());
    }

    /** 폰이 다시 로그인해야 하는 경우의 오류. */
    private ApiException invalidRefreshToken() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "다시 로그인해 주세요");
    }

    /** 토큰 저장용 해시. 256비트 난수라 bcrypt 같은 느린 해시가 필요 없다. */
    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            // Java 플랫폼은 SHA-256을 반드시 제공하므로 여기에 오지 않는다.
            throw new IllegalStateException(e);
        }
    }
}
