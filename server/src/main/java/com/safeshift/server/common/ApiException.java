package com.safeshift.server.common;

import org.springframework.http.HttpStatus;

/** 지정한 HTTP 상태와 메시지로 응답을 끝내는 예외. {@link GlobalExceptionHandler}가 처리한다. */
public class ApiException extends RuntimeException {

    private final HttpStatus status;

    public ApiException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
