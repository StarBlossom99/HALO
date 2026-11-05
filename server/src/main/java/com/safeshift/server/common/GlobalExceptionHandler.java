package com.safeshift.server.common;

import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 컨트롤러에서 난 예외를 공통 응답 형식으로 바꾼다. */
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** 서비스가 의도해서 낸 오류. */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResponse<Void>> handleApiException(ApiException e) {
        return ResponseEntity.status(e.status()).body(ApiResponse.fail(e.getMessage(), null));
    }

    /** 요청 본문이 JSON이 아니거나 필수 값이 빠진 경우. */
    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(Exception e) {
        return ResponseEntity.badRequest().body(ApiResponse.fail("요청 값이 올바르지 않습니다", null));
    }
}
