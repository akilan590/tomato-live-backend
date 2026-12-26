package com.tomato.live.entity;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Embedded;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.Check;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "orders", uniqueConstraints = @UniqueConstraint(
        name = "uk_orders_customer_key", columnNames = {"customer_id", "idempotency_key"}), indexes = {
        @Index(name = "idx_orders_customer_created", columnList = "customer_id, created_at"),
        @Index(name = "idx_orders_restaurant_status", columnList = "restaurant_id, status"),
        @Index(name = "idx_orders_rider_status", columnList = "rider_id, status")
})
@Check(constraints = "total >= 0 and ((delivery_latitude is null and delivery_longitude is null) or " +
        "(delivery_latitude is not null and delivery_longitude is not null and " +
        "delivery_latitude between -90 and 90 and delivery_longitude between -180 and 180))")
public class Order {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Version
    @ColumnDefault("0")
    @Column(nullable = false)
    private long version;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "customer_id", nullable = false)
    private User customer;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "restaurant_id", nullable = false)
    private Restaurant restaurant;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "rider_id")
    private Rider rider;

    @Column(name = "idempotency_key", nullable = false, updatable = false, length = 128)
    @ColumnDefault("gen_random_uuid()::text")
    private String idempotencyKey;

    @Embedded
    private DeliveryDestination destination;

    @OneToMany(mappedBy = "order", cascade = CascadeType.PERSIST)
    @OrderBy("lineNumber ASC")
    private List<OrderItem> items = new ArrayList<>();

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private OrderStatus status = OrderStatus.PLACED;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal total;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(nullable = false)
    private Instant updatedAt;

    protected Order() {
    }

    public Order(User customer, Restaurant restaurant, BigDecimal total) {
        this(customer, restaurant, UUID.randomUUID().toString(), null);
        this.total = total;
    }

    public Order(User customer, Restaurant restaurant, String idempotencyKey, DeliveryDestination destination) {
        if (customer.getRole() != UserRole.CUSTOMER) {
            throw new IllegalArgumentException("Expected a CUSTOMER account");
        }
        this.customer = customer;
        this.restaurant = restaurant;
        this.idempotencyKey = idempotencyKey;
        this.destination = destination;
        this.total = BigDecimal.ZERO;
    }

    public DeliveryDestination getDestination() {
        return destination;
    }

    public void addItem(String name, int quantity, BigDecimal price) {
        OrderItem item = new OrderItem(this, items.size() + 1, name, quantity, price);
        items.add(item);
        total = total.add(item.getSubtotal());
    }

    public List<OrderItem> getItems() {
        return List.copyOf(items);
    }

    public UUID getId() {
        return id;
    }

    public User getCustomer() {
        return customer;
    }

    public Restaurant getRestaurant() {
        return restaurant;
    }

    public Rider getRider() {
        return rider;
    }

    public boolean awaitingRider() {
        return status == OrderStatus.READY && rider == null;
    }

    public void assignRider(Rider rider) {
        if (!awaitingRider()) {
            throw new IllegalStateException("Order is not awaiting a rider");
        }
        this.rider = rider;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public boolean tryTransitionTo(OrderStatus next, UserRole role) {
        if (status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED) {
            return false;
        }
        boolean allowed = switch (next) {
            case PLACED -> false;
            case ACCEPTED -> status == OrderStatus.PLACED;
            case READY -> status == OrderStatus.ACCEPTED;
            case PICKED_UP -> status == OrderStatus.READY && rider != null;
            case DELIVERED -> status == OrderStatus.PICKED_UP && rider != null;
            case CANCELLED -> switch (role) {
                case CUSTOMER -> status == OrderStatus.PLACED;
                case RESTAURANT -> status != OrderStatus.PICKED_UP;
                case RIDER -> false;
                case ADMIN -> true;
            };
        };
        if (!allowed) {
            return false;
        }
        status = next;
        return true;
    }

    public BigDecimal getTotal() {
        return total;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
