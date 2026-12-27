package com.tomato.live.repository;

import com.tomato.live.entity.DispatchJob;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DispatchJobRepository extends JpaRepository<DispatchJob, UUID> {
    Optional<DispatchJob> findByOrderId(UUID orderId);

    @Query(value = """
            select exists(select 1 from dispatch_jobs where status='PENDING')
                or exists(select 1 from rider_offers where status='PENDING')
            """, nativeQuery = true)
    boolean hasPendingWork();

    @Query(value = """
            select id from dispatch_jobs
            where status = 'PENDING' and next_attempt_at <= :now
            order by next_attempt_at, id limit 20
            """, nativeQuery = true)
    List<UUID> findDueIds(Instant now);

    @Query(value = """
            select j.id from dispatch_jobs j
            join orders o on o.id=j.order_id
            join restaurants r on r.id=o.restaurant_id
            join payments p on p.order_id=o.id
            where j.status='PENDING' and j.next_attempt_at<=:now and o.id<>:orderId
              and o.status='READY' and o.rider_id is null
              and o.delivery_latitude is not null and o.delivery_longitude is not null
            order by abs(r.latitude - :lat) + abs(r.longitude - :lng), j.next_attempt_at, j.id
            limit 20
            """, nativeQuery = true)
    List<UUID> findBatchCandidates(UUID orderId, Instant now, double lat, double lng);

    @Query(value = """
            select j.* from dispatch_jobs j join orders o on o.id = j.order_id
            where j.id = :id and j.status = 'PENDING' and j.next_attempt_at <= :now
            for update of j, o skip locked
            """, nativeQuery = true)
    Optional<DispatchJob> lockDueJob(UUID id, Instant now);
}
