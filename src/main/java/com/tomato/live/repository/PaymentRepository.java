package com.tomato.live.repository;

import com.tomato.live.entity.Payment;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import java.math.BigDecimal;
import java.util.UUID;

public interface PaymentRepository extends Repository<Payment, String> {
    boolean existsByOrderId(UUID orderId);

    boolean existsByEventIdAndOrderIdAndAmount(String eventId, UUID orderId, BigDecimal amount);

    @Modifying
    @Query(value = """
            insert into payments (event_id, order_id, amount, created_at)
            values (:eventId, :orderId, :amount, current_timestamp)
            on conflict do nothing
            """, nativeQuery = true)
    int recordSuccess(String eventId, UUID orderId, BigDecimal amount);
}
