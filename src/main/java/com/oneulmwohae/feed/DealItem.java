package com.oneulmwohae.feed;

import java.time.Instant;

import com.oneulmwohae.listing.SourceType;

public record DealItem(
        long id,
        SourceType source,
        String title,
        String url,
        String imageUrl,
        String category,
        Integer price,
        Integer originalPrice,
        int discountRate,
        Instant saleEndsAt,
        String address,
        /** 요청에 위치가 있을 때만 값이 있다 */
        Integer distanceMeters,
        /** 장소 매칭으로 위치를 얻은 경우 그 장소 이름 */
        String placeTitle,
        Double latitude,
        Double longitude
) {
}
