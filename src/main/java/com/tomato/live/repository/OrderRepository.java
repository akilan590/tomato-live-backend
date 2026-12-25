package com.tomato.live.repository;

import com.tomato.live.entity.Order;
import com.tomato.live.entity.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID> {
    long countByRiderIdAndStatusNotIn(UUID riderId, Collection<OrderStatus> excludedStatuses);

    Optional<Order> findByCustomerIdAndIdempotencyKey(UUID customerId, String idempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Order> findForPaymentById(UUID id);
}
