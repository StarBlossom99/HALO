package com.safeshift.server.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.status.WorkPhase;
import com.safeshift.server.status.WorkerStatus;
import com.safeshift.server.status.WorkerStatusRepository;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 동의 철회(14단계)를 검사한다. 근무 중에 철회되면 근무 중인 작업자의 감시가 멈추므로 거절해야 하고, 근무 밖이면 동의만
 * 거짓으로 바꾸고 마지막 동의 시각은 남겨야 한다(철회 시각은 두지 않음).
 */
class WorkerAccountServiceTest {

    private static final Instant AGREED_AT = Instant.parse("2026-11-20T00:00:00Z");

    private final MeService meService = mock(MeService.class);
    private final WorkerStatusRepository statuses = mock(WorkerStatusRepository.class);
    private final WorkerAccountService service = new WorkerAccountService(meService, statuses);
    private final User worker = new User(7L, "W0007", "작업자7", "worker07", "h", Role.WORKER);
    private final WorkerStatus row = new WorkerStatus(7L);

    @BeforeEach
    void setUp() {
        worker.agreeConsent(AGREED_AT);
        given(meService.find(7L)).willReturn(worker);
        given(statuses.findForUpdate(7L)).willReturn(Optional.of(row));
    }

    /** 작업자 상태 행의 근무 단계를 바꾼다(보고 흐름 없이 단계만 시험). */
    private void phase(WorkPhase phase) {
        ReflectionTestUtils.setField(row, "phase", phase);
    }

    @Test
    void withdrawAfterWorkClearsConsentButKeepsLastAgreedAt() {
        phase(WorkPhase.OFF_WORK);

        service.withdrawConsent(7L);

        assertThat(worker.isConsentAgreed()).isFalse();
        assertThat(worker.getConsentAgreedAt()).isEqualTo(AGREED_AT);
        // 폰이 응답을 못 받아 다시 보내도 그대로 성공한다.
        service.withdrawConsent(7L);
        assertThat(worker.isConsentAgreed()).isFalse();
    }

    @Test
    void withdrawOnDutyIsRejectedWithOnDutyCode() {
        for (WorkPhase onDuty : new WorkPhase[] {WorkPhase.WORKING, WorkPhase.BREAK}) {
            phase(onDuty);
            assertThatThrownBy(() -> service.withdrawConsent(7L))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(e.code()).isEqualTo(WorkerAccountService.ON_DUTY);
                    });
            assertThat(worker.isConsentAgreed()).isTrue();
        }
    }

    @Test
    void withdrawWithoutStatusRowIsAllowed() {
        // 한 번도 상태를 보고하지 않은 작업자(근무 전)도 철회할 수 있다. 첫 근무 시작과 겹쳐도 한쪽만 이기게 행을 만들어 잠근다.
        given(statuses.findForUpdate(7L)).willReturn(Optional.empty());
        given(statuses.saveAndFlush(any(WorkerStatus.class))).willAnswer(call -> call.getArgument(0));

        service.withdrawConsent(7L);

        assertThat(worker.isConsentAgreed()).isFalse();
        verify(statuses).saveAndFlush(any(WorkerStatus.class));
    }

    @Test
    void withdrawWithStatusRowDoesNotCreateAnother() {
        phase(WorkPhase.OFF_WORK);

        service.withdrawConsent(7L);

        verify(statuses, never()).saveAndFlush(any(WorkerStatus.class));
    }
}
