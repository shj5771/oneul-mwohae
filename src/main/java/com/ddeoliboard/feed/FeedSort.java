package com.ddeoliboard.feed;

public enum FeedSort {
    /** 할인율 높은 순 */
    DISCOUNT,
    /** 판매 마감 임박 순 (마감일이 있는 상품만) */
    ENDING_SOON,
    /** 가까운 순 (위치가 있는 상품만, lat/lng 필수) */
    DISTANCE
}
