package com.safeshift.server.common;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** 컨트롤러에서 난 예외를 공통 응답 형식으로 바꾼다. */
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** 서비스가 의도해서 낸 오류. 구분 코드가 있으면 data에 {code}로 싣는다. */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResponse<Map<String, String>>> handleApiException(ApiException e) {
        Map<String, String> data = e.code() == null ? null : Map.of("code", e.code());
        return ResponseEntity.status(e.status()).body(ApiResponse.fail(e.getMessage(), data));
    }

    /** 요청 본문이 JSON이 아니거나 필수 값이 빠진 경우, 쿼리·경로 값의 형식이 틀린 경우(예: 모르는 상태 값, 시각 형식). */
    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class})
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(Exception e) {
        return ResponseEntity.badRequest().body(ApiResponse.fail("요청 값이 올바르지 않습니다", null));
    }
}
