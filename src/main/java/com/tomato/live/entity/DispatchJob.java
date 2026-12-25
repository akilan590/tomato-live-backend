package com.tomato.live.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "dispatch_jobs", indexes = @Index(name = "idx_dispatch_due", columnList = "status, next_attempt_at"))
public class DispatchJob {
    public enum Status { PENDING, PROCESSING, COMPLETED, FAILED }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "order_id", nullable = false, unique = true)
    private Order order;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status = Status.PENDING;

    @Column(nullable = false)
    private int attempts;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt = Instant.now();

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(nullable = false)
    private Instant updatedAt;

    protected DispatchJob() {
    }

    public DispatchJob(Order order) {
        this.order = order;
    }

    public Order getOrder() {
        return order;
    }

    public void start() {
        attempts++;
        status = Status.PROCESSING;
    }

    public void complete() {
        status = Status.COMPLETED;
    }

    public void requeue() {
        status = Status.PENDING;
        attempts = 0;
        nextAttemptAt = Instant.now();
    }

    public void retry() {
        status = attempts >= 5 ? Status.FAILED : Status.PENDING;
        nextAttemptAt = Instant.now().plusSeconds(5);
    }

    public Status getStatus() {
        return status;
    }

    public int getAttempts() {
        return attempts;
    }
}
