package com.safeshift.server.user;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.status.WorkerStatus;
import com.safeshift.server.status.WorkerStatusRepository;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 작업자 계정의 수집 동의와 워치 등록을 바꾼다. */
@Service
public class WorkerAccountService {

    /** 근무 중이라 동의 철회를 거절할 때 응답 data.code. 폰은 이 값으로 '근무를 종료한 뒤 철회' 안내를 띄운다(14단계). */
    public static final String ON_DUTY = "ON_DUTY";

    private final MeService meService;
    private final WorkerStatusRepository statuses;

    public WorkerAccountService(MeService meService, WorkerStatusRepository statuses) {
        this.meService = meService;
        this.statuses = statuses;
    }

    /** 수집 동의를 지금 시각으로 남긴다. 이미 동의했어도 시각을 새로 고친다. */
    @Transactional
    public void agreeConsent(long userId) {
        meService.find(userId).agreeConsent(Instant.now());
    }

    /**
     * 수집 동의를 철회한다(14단계, 2026-11-05 결정: 철회하면 근무 불가). 근무 중(근무·휴게)이면 409 `ON_DUTY`로 거절한다.
     * 근무 단계 보고와 겹쳐도 한쪽만 이기도록 계정 행과 작업자 상태 행을 차례로 잠근 뒤 단계를 보고 동의를 바꾼다. 근무 시작 보고는 같은 행을
     * 잠근 뒤 계정을 읽으므로([com.safeshift.server.status.WorkerStatusService#reportPhase]), 철회가 먼저 커밋되면 403
     * CONSENT_REQUIRED로 막힌다. 아직 상태 행이 없는 작업자(보고한 적 없음)도 행을 만들어 잠근다. 잠글 행이 없으면 첫 근무 시작과
     * 겹칠 때 근무가 옛 동의 값으로 열릴 수 있다(PR #145 리뷰). 이미 철회했어도 다시 부르면 그대로 성공한다(폰이 다시 보내도 됨).
     * 계정·근무 이력·알림 기록은 지우지 않는다(생체값은 원래 서버에 없음).
     */
    @Transactional
    public void withdrawConsent(long userId) {
        // 잠금 순서는 계정 → 상태 행이다(이슈 #150). 상태 행을 만들면 외래 키 검사로 계정 행에 공유 잠금이 걸리므로, 상태 행을
        // 먼저 잠그고 계정을 고치면 첫 근무 시작과 서로 기다린다. 행이 없으면 근무 전·정상 상태로 만든다(WorkerStatusService의
        // lockOrCreate와 같다).
        User user = meService.findForUpdate(userId);
        statuses.insertIfAbsent(userId);
        WorkerStatus row = statuses.findForUpdate(userId).orElseThrow();
        if (row.getPhase().isOnDuty()) {
            throw new ApiException(HttpStatus.CONFLICT, "근무 중에는 동의를 철회할 수 없습니다. 근무를 종료한 뒤 철회해 주세요", ON_DUTY);
        }
        user.withdrawConsent();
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
