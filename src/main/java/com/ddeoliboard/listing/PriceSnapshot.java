package com.ddeoliboard.listing;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

@Entity
@Table(name = "price_snapshot")
public class PriceSnapshot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "listing_id")
    private Listing listing;

    private Integer price;
    private Integer originalPrice;

    @Column(nullable = false)
    private Instant capturedAt;

    protected PriceSnapshot() {
    }

    public static PriceSnapshot of(Listing listing, Instant now) {
        PriceSnapshot s = new PriceSnapshot();
        s.listing = listing;
        s.price = listing.getPrice();
        s.originalPrice = listing.getOriginalPrice();
        s.capturedAt = now;
        return s;
    }

    public Integer getPrice() { return price; }
    public Integer getOriginalPrice() { return originalPrice; }
    public Instant getCapturedAt() { return capturedAt; }
}
