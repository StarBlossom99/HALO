package com.safeshift.server.user;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** 계정 조회. */
public interface UserRepository extends JpaRepository<User, Long> {

    /** 로그인 아이디로 계정을 찾는다. */
    Optional<User> findByLoginId(String loginId);

    /** 계정 행을 잠그고 읽는다(동의 철회, 이슈 #150). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :userId")
    Optional<User> findForUpdate(@Param("userId") Long userId);

    /** 역할별 계정을 사번순으로. 관리자 작업자 목록에 쓴다. */
    List<User> findByRoleOrderByEmployeeNoAsc(Role role);

    /** FCM 토큰이 있는 [role] 계정. 알림 푸시를 보낼 관리자를 고른다(8단계). */
    List<User> findByRoleAndFcmTokenIsNotNull(Role role);

    /**
     * [token]을 [userId]가 아닌 계정에서 지운다. 한 폰에서 다른 계정으로 로그인하면 같은 토큰이 앞 계정에 남아,
     * 작업자로 바꾼 폰에 관리자 알림이 가는 일을 막는다(8단계).
     */
    @Modifying
    @Query("update User u set u.fcmToken = null where u.fcmToken = :token and u.id <> :userId")
    int clearFcmTokenOfOthers(@Param("token") String token, @Param("userId") Long userId);

    /** 더는 쓸 수 없는 FCM 토큰들을 지운다(FCM이 등록 해제·잘못된 토큰이라고 답한 것). */
    @Modifying
    @Query("update User u set u.fcmToken = null where u.fcmToken in :tokens")
    int clearFcmTokens(@Param("tokens") Collection<String> tokens);
}
