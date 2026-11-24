package com.safeshift.server.auth;

import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** refresh 토큰 저장소. */
public interface RefreshTokenRepository extends JpaRepository<RefreshToken, Long> {

    /** 해시로 토큰을 찾는다. */
    Optional<RefreshToken> findByTokenHash(String tokenHash);

    /**
     * 토큰의 만료 시각을 [latest]로 앞당긴다. 이미 그보다 이르면 그대로 둔다. 갱신에 쓴 토큰을 유예 시간 뒤에
     * 끝내는 데 쓰며, 같은 토큰을 여러 번 써도 만료 시각이 늦춰지지 않는다.
     */
    @Modifying
    @Query("update RefreshToken t set t.expiresAt = :latest where t.tokenHash = :tokenHash and t.expiresAt > :latest")
    void expireNoLaterThan(@Param("tokenHash") String tokenHash, @Param("latest") Instant latest);

    /** 계정의 토큰을 모두 지운다. 로그아웃에 쓴다. */
    @Modifying
    @Query("delete from RefreshToken t where t.userId = :userId")
    void deleteAllOfUser(@Param("userId") Long userId);

    /**
     * 같은 계열(로그인 한 번에서 회전으로 이어진 토큰)을 모두 지운다. 웹 세션 로그아웃에 쓴다. 다른 계정의 행은
     * 건드리지 않도록 [userId]도 함께 본다.
     */
    @Modifying
    @Query("delete from RefreshToken t where t.userId = :userId and t.familyId = :familyId")
    void deleteFamily(@Param("userId") Long userId, @Param("familyId") String familyId);

    /** 계정의 만료된 토큰을 지운다. 쓰이지 않은 행이 쌓이지 않게 한다. */
    @Modifying
    @Query("delete from RefreshToken t where t.userId = :userId and t.expiresAt <= :now")
    void deleteExpiredOfUser(@Param("userId") Long userId, @Param("now") Instant now);
}
