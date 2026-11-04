package com.oneulmwohae.common;

/** 400 으로 응답할 클라이언트 입력 오류. */
public class BadRequestException extends RuntimeException {

    public BadRequestException(String message) {
        super(message);
    }
}
