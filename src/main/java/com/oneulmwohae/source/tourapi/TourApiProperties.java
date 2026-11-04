package com.oneulmwohae.source.tourapi;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 한국관광공사 국문 관광정보 서비스 (KorService2).
 * 개발계정 호출 한도는 하루 1,000건이므로 page-size 를 크게 잡아 호출 수를 줄인다.
 */
@ConfigurationProperties(prefix = "oneulmwohae.tourapi")
public record TourApiProperties(
        String serviceKey,
        String baseUrl,
        /** 법정동 시도 코드. 부산 = 26 */
        String regionCode,
        /** areaBasedList2 로 가져올 관광타입. 28 = 레포츠 (축제는 searchFestival2 로 따로 가져온다) */
        List<Integer> contentTypes,
        boolean includeFestivals,
        int pageSize,
        Duration timeout
) {
}
