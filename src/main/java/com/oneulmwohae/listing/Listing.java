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
     * @return 내용이 바뀌었으면 true. 그대로면 last_seen_at 만 갱신하고 false.
     */
    public boolean refresh(CollectedListing c, Instant now) {
        lastSeenAt = now;
        boolean revived = status == ListingStatus.EXPIRED;
        if (!revived && Objects.equals(contentHash, c.contentHash())) {
            return false;
        }
        apply(c, now);
        return true;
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
        location = c.hasLocation()
                ? WGS84.createPoint(new Coordinate(c.longitude(), c.latitude()))
                : null;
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
    public Point getLocation() { return location; }
    public ListingStatus getStatus() { return status; }
    public Instant getLastSeenAt() { return lastSeenAt; }
}
