package com.oneulmwohae.matching;

import java.time.Duration;

/** 위치 매칭에 쓰는 장소 목록. 지금은 TourAPI 구현 하나. */
public interface PlaceCatalog {

    boolean isStale(Duration maxAge);

    /** @return 동기화한 장소 수 */
    int sync();
}
