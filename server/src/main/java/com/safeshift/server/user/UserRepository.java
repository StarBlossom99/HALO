package com.safeshift.server.user;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/** 계정 조회. */
public interface UserRepository extends JpaRepository<User, Long> {

    /** 로그인 아이디로 계정을 찾는다. */
    Optional<User> findByLoginId(String loginId);

    /** 역할별 계정을 사번순으로. 관리자 작업자 목록에 쓴다. */
    List<User> findByRoleOrderByEmployeeNoAsc(Role role);
}
