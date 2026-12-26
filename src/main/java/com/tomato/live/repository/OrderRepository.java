package com.tomato.live.repository;

import com.tomato.live.entity.Order;
import com.tomato.live.entity.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID> {
    interface TrackingView {
        UUID getCustomerId();
        UUID getRestaurantId();
        double getRestaurantLatitude();
        double getRestaurantLongitude();
        Double getDeliveryLatitude();
        Double getDeliveryLongitude();
        UUID getRiderId();
        OrderStatus getStatus();
        Instant getUpdatedAt();
        Double getLatitude();
        Double getLongitude();
        Instant getLocationTime();
    }

    @Query("""
            select o.customer.id as customerId, r.id as restaurantId,
                   r.latitude as restaurantLatitude, r.longitude as restaurantLongitude,
                   o.destination.latitude as deliveryLatitude, o.destination.longitude as deliveryLongitude,
                   o.rider.id as riderId, o.status as status, o.updatedAt as updatedAt,
                   l.latitude as latitude, l.longitude as longitude, l.updatedAt as locationTime
            from Order o join o.restaurant r left join RiderLocation l on l.id = o.rider.id
            where o.id = :orderId
            """)
    Optional<TrackingView> findTrackingView(UUID orderId);

    @Query(value = """
            select id from orders where customer_id = :customerId
            order by (status in ('DELIVERED', 'CANCELLED')), created_at desc, id desc
            limit 1
            """, nativeQuery = true)
    Optional<UUID> latestRelevantId(UUID customerId);

    long countByRiderIdAndStatusNotIn(UUID riderId, Collection<OrderStatus> excludedStatuses);

    Optional<Order> findByCustomerIdAndIdempotencyKey(UUID customerId, String idempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Order> findForUpdateById(UUID id);
}
