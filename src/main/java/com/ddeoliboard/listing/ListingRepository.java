package com.ddeoliboard.listing;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ListingRepository extends JpaRepository<Listing, Long> {

    List<Listing> findBySourceAndExternalIdIn(SourceType source, Collection<String> externalIds);

    Optional<Listing> findBySourceAndExternalId(SourceType source, String externalId);

    /** 이번 수집(seenBefore 이후)에서 한 번도 보이지 않은 ACTIVE 상품을 만료 처리한다. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update Listing l
               set l.status = com.ddeoliboard.listing.ListingStatus.EXPIRED, l.updatedAt = :now
             where l.source = :source
               and l.status = com.ddeoliboard.listing.ListingStatus.ACTIVE
               and l.lastSeenAt < :seenBefore
            """)
    int expireNotSeenSince(@Param("source") SourceType source,
                           @Param("seenBefore") Instant seenBefore,
                           @Param("now") Instant now);
}
