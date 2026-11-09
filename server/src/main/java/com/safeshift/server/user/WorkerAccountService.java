package com.safeshift.server.user;

import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 작업자 계정의 수집 동의와 워치 등록을 바꾼다. */
@Service
public class WorkerAccountService {

    private final MeService meService;

    public WorkerAccountService(MeService meService) {
        this.meService = meService;
    }

    /** 수집 동의를 지금 시각으로 남긴다. 이미 동의했어도 시각을 새로 고친다. */
    @Transactional
    public void agreeConsent(long userId) {
        meService.find(userId).agreeConsent(Instant.now());
    }

    /** 워치 노드 id를 등록하고 등록한 값을 돌려준다. 앞뒤 공백은 지운다. */
    @Transactional
    public String registerWatch(long userId, String nodeId) {
        String trimmed = nodeId.trim();
        meService.find(userId).registerWatch(trimmed);
        return trimmed;
    }

    /** 등록된 워치 노드 id. 없으면 null이다. */
    @Transactional(readOnly = true)
    public String watchNodeId(long userId) {
        return meService.find(userId).getWatchNodeId();
    }
}
