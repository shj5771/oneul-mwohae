package com.ddeoliboard.collect;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 소스 어댑터가 돌려주는 공통 형식. 소스마다 다른 응답(API JSON, HTML)을 여기로 맞춘다.
 * 가격·위치 등 소스가 주지 않는 값은 null 로 둔다.
 */
public record CollectedListing(
        String externalId,
        String title,
        String url,
        String imageUrl,
        String category,
        Integer price,
        Integer originalPrice,
        Double latitude,
        Double longitude,
        String address,
        Instant saleEndsAt
) {

    /** 저장할 수 없는 항목인지. 하나가 이상해도 수집 전체를 실패시키지 않고 건너뛴다. */
    public boolean isValid() {
        return notBlank(externalId) && externalId.length() <= 100
                && notBlank(title)
                && notBlank(url)
                && (price == null || price >= 0)
                && (originalPrice == null || originalPrice >= 0)
                && (latitude == null) == (longitude == null);
    }

    public boolean hasLocation() {
        return latitude != null && longitude != null;
    }

    /** 내용이 바뀌었는지 비교하기 위한 해시. 필드 순서를 바꾸면 전부 '변경'으로 잡히므로 주의. */
    public String contentHash() {
        String joined = Stream.of(title, url, imageUrl, category, price, originalPrice,
                        latitude, longitude, address, saleEndsAt)
                .map(v -> Objects.toString(v, ""))
                .collect(Collectors.joining("\u001F"));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(joined.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
