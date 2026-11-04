package com.oneulmwohae.collect;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface CollectionRunRepository extends JpaRepository<CollectionRun, Long> {

    /** 최근 SUCCESS 수집 n회의 유효 건수 평균. 기록이 없으면 null. */
    @Query(value = """
            select avg(t.valid_count) from (
                select fetched_count - skipped_count as valid_count
                  from collection_run
                 where source = :source and status = 'SUCCESS'
                 order by started_at desc
                 limit :n
            ) t
            """, nativeQuery = true)
    Double averageValidCountOfRecentSuccess(@Param("source") String source, @Param("n") int n);
}
