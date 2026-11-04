package com.oneulmwohae.feed;

public enum FeedSort {
    /** 할인율 높은 순 (정가 대비 할인과 최근 30일 최저가 대비 인하 중 큰 값) */
    DISCOUNT,
    /** 판매 마감 임박 순 (마감일이 있는 상품만) */
    ENDING_SOON,
    /** 가까운 순 (위치가 있는 상품만, lat/lng 필수) */
    DISTANCE
}
