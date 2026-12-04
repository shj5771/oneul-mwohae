package com.oneulmwohae.listing;

import java.time.Instant;
import java.util.Objects;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.PrecisionModel;

import com.oneulmwohae.collect.CollectedListing;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "listing")
public class Listing {

    private static final GeometryFactory WGS84 = new GeometryFactory(new PrecisionModel(), 4326);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private SourceType source;

    @Column(nullable = false, length = 100)
    private String externalId;

    @Column(nullable = false, length = 300)
    private String title;

    @Column(nullable = false, length = 1000)
    private String url;

    private String imageUrl;
    private String category;
    private Integer price;
    private Integer originalPrice;

    @Column(columnDefinition = "geometry(Point,4326)")
    private Point location;

    private String address;
    private Instant saleEndsAt;

    /** 가격 인하 기준가(직전 30일 최저가). 인하가 아니면 null */
    private Integer dropReferencePrice;
    private Instant priceDroppedAt;

    /** 장소 매칭 결과 (PlaceMatcher 가 SQL 로 갱신한다) */
    @Column(insertable = false, updatable = false)
    private Long placeId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ListingStatus status;

    @Column(nullable = false, length = 64)
    private String contentHash;

    @Column(nullable = false)
    private Instant firstSeenAt;

    @Column(nullable = false)
    private Instant lastSeenAt;

    @Column(nullable = false)
    private Instant updatedAt;

    protected Listing() {
    }

    public static Listing create(SourceType source, CollectedListing c, Instant now) {
        Listing l = new Listing();
        l.source = source;
        l.externalId = c.externalId();
        l.firstSeenAt = now;
        l.apply(c, now);
        return l;
    }

    /**
     * 이번 수집 결과를 반영한다.
     *
     * @param touch false 면 내용이 그대로일 때 이 행을 건드리지 않는다 ('봤다'는 표시를 listing_seen 에 남기는 경우)
     * @return 내용이 바뀌었으면 true
     */
    public boolean refresh(CollectedListing c, Instant now, boolean touch) {
        if (touch || status == ListingStatus.EXPIRED || !Objects.equals(contentHash, c.contentHash())) {
            lastSeenAt = now;
        }
        boolean revived = status == ListingStatus.EXPIRED;
        if (!revived && Objects.equals(contentHash, c.contentHash())) {
            return false;
        }
        apply(c, now);
        return true;
    }

    /**
     * 가격이 바뀐 뒤 호출한다. 새 가격이 기준가(직전 30일 최저가)보다 낮으면 인하로 기록하고,
     * 아니면(올랐거나, 올렸다 내린 가짜 할인) 인하 표시를 지운다.
     */
    public void recordPriceChange(Integer lowestBefore, Instant now) {
        if (price != null && lowestBefore != null && price < lowestBefore) {
            dropReferencePrice = lowestBefore;
            priceDroppedAt = now;
        } else {
            dropReferencePrice = null;
            priceDroppedAt = null;
        }
    }

    public boolean priceDiffers(CollectedListing c) {
        return !Objects.equals(price, c.price()) || !Objects.equals(originalPrice, c.originalPrice());
    }

    private void apply(CollectedListing c, Instant now) {
        title = c.title();
        url = c.url();
        imageUrl = c.imageUrl();
        category = c.category();
        price = c.price();
        originalPrice = c.originalPrice();
        if (c.hasLocation()) {
            location = WGS84.createPoint(new Coordinate(c.longitude(), c.latitude()));
        } else if (placeId == null) {
            location = null;
        }
        // 소스가 위치를 안 주고 장소 매칭으로 위치를 얻은 상품은 그 위치를 유지한다.
        // 내용이 바뀌면 updated_at 이 갱신돼서 다음 매칭 때 다시 비교된다.
        address = c.address();
        saleEndsAt = c.saleEndsAt();
        status = ListingStatus.ACTIVE;
        contentHash = c.contentHash();
        lastSeenAt = now;
        updatedAt = now;
    }

    public Long getId() { return id; }
    public SourceType getSource() { return source; }
    public String getExternalId() { return externalId; }
    public String getTitle() { return title; }
    public String getUrl() { return url; }
    public Integer getPrice() { return price; }
    public Integer getOriginalPrice() { return originalPrice; }
    public Integer getDropReferencePrice() { return dropReferencePrice; }
    public Instant getPriceDroppedAt() { return priceDroppedAt; }
    public Point getLocation() { return location; }
    public ListingStatus getStatus() { return status; }
    public Instant getLastSeenAt() { return lastSeenAt; }
}
