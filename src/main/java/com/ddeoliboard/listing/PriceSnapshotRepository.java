package com.ddeoliboard.listing;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

public interface PriceSnapshotRepository extends JpaRepository<PriceSnapshot, Long> {

    List<PriceSnapshot> findByListingOrderByCapturedAtAsc(Listing listing);
}
