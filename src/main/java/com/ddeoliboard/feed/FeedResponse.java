package com.ddeoliboard.feed;

import java.util.List;

/** nextCursor 가 null 이면 마지막 페이지. */
public record FeedResponse(List<DealItem> items, String nextCursor) {
}
