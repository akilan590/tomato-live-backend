package com.tomato.live.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.Check;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@Entity
@Check(constraints = "second_order_id is null or second_order_id <> order_id")
@Table(name = "rider_offers", indexes = {
        @Index(name = "idx_offers_rider_status", columnList = "rider_id, status"),
        @Index(name = "idx_offers_order", columnList = "order_id"),
        @Index(name = "idx_offers_second_order", columnList = "second_order_id"),
        @Index(name = "idx_offers_expiry", columnList = "status, expires_at")
})
public class RiderOffer {
    public enum Status { PENDING, ACCEPTED, REJECTED, EXPIRED }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "order_id", nullable = false)
    private Order order;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "second_order_id", updatable = false)
    private Order secondOrder;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "rider_id", nullable = false)
    private Rider rider;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status = Status.PENDING;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    public UUID getId() {
        return id;
    }

    public UUID getOrderId() {
        return order.getId();
    }

    public List<UUID> getOrderIds() {
        return secondOrder == null ? List.of(getOrderId()) : List.of(getOrderId(), secondOrder.getId());
    }

    public UUID getRiderId() {
        return rider.getId();
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    protected RiderOffer() {
    }

    public RiderOffer(Order order, Rider rider) {
        this(order, null, rider);
    }

    public RiderOffer(Order order, Order secondOrder, Rider rider) {
        this.order = order;
        this.secondOrder = secondOrder;
        this.rider = rider;
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        this.expiresAt = createdAt.plusSeconds(30);
    }
}
