package com.oneulmwohae.listing;

import java.time.Instant;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PriceSnapshotRepository extends JpaRepository<PriceSnapshot, Long> {

    List<PriceSnapshot> findByListingOrderByCapturedAtAsc(Listing listing);

    @Query("select min(s.price) from PriceSnapshot s where s.listing = :listing and s.capturedAt >= :since")
    Integer lowestPriceSince(@Param("listing") Listing listing, @Param("since") Instant since);
}
