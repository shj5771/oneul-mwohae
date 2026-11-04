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
        Integer distanceMeters
) {
}
