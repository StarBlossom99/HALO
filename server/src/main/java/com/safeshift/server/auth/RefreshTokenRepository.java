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
     * 토큰을 지우고 지운 행 수를 돌려준다. 같은 토큰으로 동시에 갱신해도 1이 나오는 요청은 하나뿐이다.
     */
    @Modifying
    @Query("delete from RefreshToken t where t.tokenHash = :tokenHash")
    int consume(@Param("tokenHash") String tokenHash);

    /** 계정의 토큰을 모두 지운다. 로그아웃에 쓴다. */
    @Modifying
    @Query("delete from RefreshToken t where t.userId = :userId")
    void deleteAllOfUser(@Param("userId") Long userId);

    /** 계정의 만료된 토큰을 지운다. 쓰이지 않은 행이 쌓이지 않게 한다. */
    @Modifying
    @Query("delete from RefreshToken t where t.userId = :userId and t.expiresAt <= :now")
    void deleteExpiredOfUser(@Param("userId") Long userId, @Param("now") Instant now);
}
