package com.safeshift.server.user;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** 로그인 계정. 회원가입이 없어 미리 만든 계정을 쓰고, 첫 로그인 상태와 등록 워치만 바꾼다. */
@Entity
@Table(name = "users")
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "user_id")
    private Long id;

    @Column(name = "emp_no", nullable = false)
    private String employeeNo;

    @Column(nullable = false)
    private String name;

    @Column(name = "login_id", nullable = false)
    private String loginId;

    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Role role;

    // 첫 로그인 때 비밀번호를 바꿔야 하는지. 바꾸면 거짓이 된다.
    @Column(name = "must_change_password", nullable = false)
    private boolean mustChangePassword;

    // 생체 정보 수집에 동의했는지와 마지막 동의 시각.
    @Column(name = "consent_agreed", nullable = false)
    private boolean consentAgreed;

    @Column(name = "consent_agreed_at")
    private Instant consentAgreedAt;

    // 등록한 워치의 Wear OS 노드 id. 아직 등록하지 않았으면 null이다.
    @Column(name = "watch_node_id")
    private String watchNodeId;

    // 관리자의 담당 구역(V6). 관리자 화면이 처음에 이 구역의 작업자를 보여 준다. 작업자와 담당 구역 없는 관리자는 null이다.
    @Column(name = "managed_zone_id")
    private Long managedZoneId;

    // 출생연도(V6). 작업자 '내 정보'의 나이 표시와 13단계 최소 안전선(180 − 나이)에 쓴다. 나이는 폰이 계산한다.
    @Column(name = "birth_year", columnDefinition = "SMALLINT")
    private Integer birthYear;

    // 마지막으로 로그인한 폰의 FCM 등록 토큰(V7, 8단계). 로그아웃하면 지운다. 관리자는 알림 푸시, 작업자는 9단계 SOS 해제를 받는다.
    @Column(name = "fcm_token", length = 512)
    private String fcmToken;

    /** JPA 전용 기본 생성자. */
    protected User() {
    }

    /** 테스트에서 저장소 없이 계정을 만들 때 쓴다. 첫 로그인 전 상태로 만든다. */
    public User(Long id, String employeeNo, String name, String loginId, String passwordHash, Role role) {
        this.id = id;
        this.employeeNo = employeeNo;
        this.name = name;
        this.loginId = loginId;
        this.passwordHash = passwordHash;
        this.role = role;
        this.mustChangePassword = true;
    }

    /** 비밀번호 해시를 바꾸고 첫 로그인 변경을 마친 것으로 둔다. */
    public void changePassword(String newPasswordHash) {
        this.passwordHash = newPasswordHash;
        this.mustChangePassword = false;
    }

    /** 수집 동의를 [at] 시각으로 남긴다. */
    public void agreeConsent(Instant at) {
        this.consentAgreed = true;
        this.consentAgreedAt = at;
    }

    /**
     * 수집 동의를 철회한다(14단계). 철회 시각은 남기지 않고(2026-11-05 결정), 마지막 동의 시각(`consent_agreed_at`)은 그대로
     * 둔다. 다시 동의하면 [agreeConsent]가 시각을 새로 남긴다.
     */
    public void withdrawConsent() {
        this.consentAgreed = false;
    }

    /** 계정의 워치를 [nodeId]로 등록한다. 이전 워치는 덮어쓴다. */
    public void registerWatch(String nodeId) {
        this.watchNodeId = nodeId;
    }

    /** 관리자의 담당 구역을 [zoneId]로 바꾼다. null이면 담당 구역 없음(처음부터 전체)이다. */
    public void assignManagedZone(Long zoneId) {
        this.managedZoneId = zoneId;
    }

    public Long getId() {
        return id;
    }

    public String getEmployeeNo() {
        return employeeNo;
    }

    public String getName() {
        return name;
    }

    public String getLoginId() {
        return loginId;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public Role getRole() {
        return role;
    }

    public boolean isMustChangePassword() {
        return mustChangePassword;
    }

    public boolean isConsentAgreed() {
        return consentAgreed;
    }

    public Instant getConsentAgreedAt() {
        return consentAgreedAt;
    }

    public String getWatchNodeId() {
        return watchNodeId;
    }

    public Long getManagedZoneId() {
        return managedZoneId;
    }

    public Integer getBirthYear() {
        return birthYear;
    }

    /** 이 계정 폰의 FCM 토큰을 [token]으로 바꾼다. null이면 지운다(로그아웃). */
    public void updateFcmToken(String token) {
        this.fcmToken = token;
    }

    public String getFcmToken() {
        return fcmToken;
    }
}
