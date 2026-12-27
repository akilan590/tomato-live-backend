package com.tomato.live.repository;

import com.tomato.live.entity.RiderOffer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Set;
import java.util.UUID;

public interface RiderOfferRepository extends JpaRepository<RiderOffer, UUID> {
    @Query(value = """
            select f.* from rider_offers f join orders o on o.id=f.order_id
            left join orders second_order on second_order.id=f.second_order_id
            where f.rider_id=:riderId and f.status='PENDING' and f.expires_at > clock_timestamp()
              and o.status='READY' and o.rider_id is null
              and (f.second_order_id is null or (second_order.status='READY' and second_order.rider_id is null))
            order by f.expires_at, f.id
            """, nativeQuery = true)
    List<RiderOffer> findLiveOffers(UUID riderId);

    @Query(value = """
            select id from rider_offers where status='PENDING' and expires_at <= statement_timestamp()
            order by expires_at limit 100
            """, nativeQuery = true)
    List<UUID> findExpiredIds();

    @Query("select f.rider.id from RiderOffer f where f.order.id = :orderId or f.secondOrder.id = :orderId")
    Set<UUID> previousRiders(UUID orderId);

    @Query("select count(f) > 0 from RiderOffer f where (f.order.id = :orderId or f.secondOrder.id = :orderId) and f.status = :status")
    boolean existsByOrderIdAndStatus(UUID orderId, RiderOffer.Status status);

    @Modifying
    @Query(value = """
            update rider_offers set status=:decision
            where id=:id and rider_id=:riderId and order_id=:orderId
              and status='PENDING' and expires_at > clock_timestamp()
            """, nativeQuery = true)
    int decide(UUID id, UUID riderId, UUID orderId, String decision);

    @Modifying
    @Query(value = """
            update rider_offers set status='EXPIRED'
            where id=:id and status='PENDING' and expires_at <= clock_timestamp()
            """, nativeQuery = true)
    int expire(UUID id);

    @Modifying
    @Query(value = """
            update rider_offers set status='EXPIRED' where (order_id=:orderId or second_order_id=:orderId) and status='PENDING'
            """, nativeQuery = true)
    void closeOtherOffers(UUID orderId);
}
