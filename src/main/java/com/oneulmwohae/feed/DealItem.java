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
        /** 판매처가 준 정가 대비 할인율 */
        int discountRate,
        /** 최근 30일 최저가 대비 인하율 (정가가 없는 소스용) */
        int dropRate,
        /** 인하 기준가 (최근 30일 최저가) */
        Integer dropReferencePrice,
        Instant priceDroppedAt,
        /** 할인순 정렬 기준: discountRate 와 dropRate 중 큰 값 */
        int dealRate,
        Instant saleEndsAt,
        String address,
        /** 요청에 위치가 있을 때만 값이 있다 */
        Integer distanceMeters,
        /** 장소 매칭으로 위치를 얻은 경우 그 장소 이름 */
        String placeTitle,
        Double latitude,
        Double longitude,
        Long placeId,
        /** 같은 장소에 묶인 상품 수(자신 포함). 장소 매칭이 안 됐으면 1 */
        int offerCount
) {
}
