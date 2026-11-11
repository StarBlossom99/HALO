package com.safeshift.server.common;

import org.springframework.http.HttpStatus;

/**
 * 지정한 HTTP 상태와 메시지로 응답을 끝내는 예외. {@link GlobalExceptionHandler}가 처리한다.
 * [code]가 있으면 응답 data에 {code}로 실어, 같은 상태 코드 안에서 폰이 이유를 구분하게 한다
 * (예: 근무 시작 403의 CONSENT_REQUIRED, 7단계).
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public ApiException(HttpStatus status, String message) {
        this(status, message, null);
    }

    /** 폰이 구분해야 하는 오류. [code]는 응답 data.code로 나간다. */
    public ApiException(HttpStatus status, String message, String code) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    /** 오류 구분 코드. 없으면 null이다. */
    public String code() {
        return code;
    }
}
