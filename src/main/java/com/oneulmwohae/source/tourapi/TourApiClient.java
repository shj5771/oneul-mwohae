package com.oneulmwohae.source.tourapi;

import java.util.Map;

/** TourAPI 오퍼레이션 하나를 호출해 응답 본문을 돌려준다. 테스트에서 가짜로 바꿔 끼우기 위한 경계. */
public interface TourApiClient {

    String get(String operation, Map<String, String> params);
}
