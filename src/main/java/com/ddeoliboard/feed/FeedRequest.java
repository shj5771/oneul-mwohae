package com.ddeoliboard.feed;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * GET /api/deals 쿼리 파라미터.
 * 예) /api/deals?lat=35.1587&lng=129.1604&radiusKm=20&sort=DISTANCE&minDiscount=30
 */
public record FeedRequest(
        @DecimalMin("-90") @DecimalMax("90") Double lat,
        @DecimalMin("-180") @DecimalMax("180") Double lng,
        @DecimalMin(value = "0", inclusive = false) @DecimalMax("100") Double radiusKm,
        FeedSort sort,
        String category,
        @Min(0) @Max(99) Integer minDiscount,
        String cursor,
        @Min(1) @Max(50) Integer size
) {

    public FeedSort sortOrDefault() {
        return sort == null ? FeedSort.DISCOUNT : sort;
    }

    public int sizeOrDefault() {
        return size == null ? 20 : size;
    }

    public boolean hasPosition() {
        return lat != null && lng != null;
    }

    @AssertTrue(message = "lat 와 lng 는 함께 보내야 합니다")
    public boolean isPositionComplete() {
        return (lat == null) == (lng == null);
    }

    @AssertTrue(message = "radiusKm 나 sort=DISTANCE 를 쓰려면 lat/lng 가 필요합니다")
    public boolean isPositionPresentWhenNeeded() {
        boolean needsPosition = radiusKm != null || sort == FeedSort.DISTANCE;
        return !needsPosition || hasPosition();
    }
}
