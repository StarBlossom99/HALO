package com.safeshift.server.user;

import com.safeshift.server.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** 로그인한 사람의 정보를 모은다. */
@Service
public class MeService {

    private final UserRepository userRepository;

    public MeService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    /** [userId] 계정의 이름과 사번을 돌려준다. 토큰은 유효한데 계정이 지워졌으면 401이다. */
    public MeResponse getMe(long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "계정을 찾을 수 없습니다"));
        return new MeResponse(user.getName(), user.getEmployeeNo());
    }
}
