package com.oneulmwohae.source.tourapi;

/** TourAPI 호출·응답 오류. 메시지에 서비스 키가 들어간 URL을 넣지 않는다. */
public class TourApiException extends RuntimeException {

    public TourApiException(String message) {
        super(message);
    }
}
