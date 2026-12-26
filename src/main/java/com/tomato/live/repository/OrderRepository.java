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
                   o.rider.id as riderId, o.status as status, o.updatedAt as updatedAt,
                   l.latitude as latitude, l.longitude as longitude, l.updatedAt as locationTime
            from Order o join o.restaurant r left join RiderLocation l on l.id = o.rider.id
            where o.id = :orderId
            """)
    Optional<TrackingView> findTrackingView(UUID orderId);

    long countByRiderIdAndStatusNotIn(UUID riderId, Collection<OrderStatus> excludedStatuses);

    Optional<Order> findByCustomerIdAndIdempotencyKey(UUID customerId, String idempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Order> findForUpdateById(UUID id);
}
