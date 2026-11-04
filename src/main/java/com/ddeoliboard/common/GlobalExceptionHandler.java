package com.ddeoliboard.common;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.validation.BindException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    /** 쿼리 파라미터 타입 오류·검증 실패 (MethodArgumentNotValidException 도 BindException 의 하위 타입) */
    @ExceptionHandler(BindException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ErrorResponse handleBind(BindException e) {
        List<String> details = e.getAllErrors().stream()
                .map(err -> err.getDefaultMessage() == null ? err.toString() : err.getDefaultMessage())
                .toList();
        return new ErrorResponse("INVALID_REQUEST", "요청 값이 올바르지 않습니다", details);
    }

    @ExceptionHandler(BadRequestException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ErrorResponse handleBadRequest(BadRequestException e) {
        return new ErrorResponse("INVALID_REQUEST", e.getMessage(), List.of());
    }
}
