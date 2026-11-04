package com.oneulmwohae.feed;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

/**
 * 키셋 페이징 커서. 마지막으로 내려준 항목의 (정렬 키, id)를 담는다.
 * OFFSET 방식과 달리 페이지를 넘기는 사이 새 상품이 들어와도 중복·누락이 없고, 깊은 페이지도 느려지지 않는다.
 * 클라이언트에는 불투명한 문자열로만 보인다.
 */
record FeedCursor(FeedSort sort, String key, long id) {

    static FeedCursor ofDiscount(int discountRate, long id) {
        return new FeedCursor(FeedSort.DISCOUNT, Integer.toString(discountRate), id);
    }

    static FeedCursor ofEnding(Instant saleEndsAt, long id) {
        return new FeedCursor(FeedSort.ENDING_SOON, saleEndsAt.toString(), id);
    }

    static FeedCursor ofDistance(double meters, long id) {
        return new FeedCursor(FeedSort.DISTANCE, Double.toString(meters), id);
    }

    String encode() {
        String raw = sort.name() + "|" + key + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** 다른 정렬에서 만든 커서이거나 형식이 깨졌으면 {@link InvalidCursorException}. */
    static FeedCursor decode(String encoded, FeedSort expected) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
            String[] parts = raw.split("\\|", -1);
            if (parts.length != 3) {
                throw new InvalidCursorException();
            }
            FeedCursor cursor = new FeedCursor(FeedSort.valueOf(parts[0]), parts[1], Long.parseLong(parts[2]));
            if (cursor.sort != expected) {
                throw new InvalidCursorException();
            }
            // 키 형식 검증
            switch (cursor.sort) {
                case DISCOUNT -> cursor.discountKey();
                case ENDING_SOON -> cursor.endingKey();
                case DISTANCE -> cursor.distanceKey();
            }
            return cursor;
        } catch (IllegalArgumentException | java.time.format.DateTimeParseException e) {
            throw new InvalidCursorException();
        }
    }

    int discountKey() { return Integer.parseInt(key); }
    Instant endingKey() { return Instant.parse(key); }
    double distanceKey() { return Double.parseDouble(key); }

    static class InvalidCursorException extends com.oneulmwohae.common.BadRequestException {
        InvalidCursorException() {
            super("cursor 가 올바르지 않습니다");
        }
    }
}
