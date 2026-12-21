package com.tomato.live.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapsId;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import org.hibernate.annotations.Check;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "riders", indexes = {
        @Index(name = "idx_riders_availability_update", columnList = "availability, last_location_update")
})
@Check(constraints = "capacity > 0 and (" +
        "(latitude is null and longitude is null and last_location_update is null and availability = 'OFFLINE') or " +
        "(latitude is not null and longitude is not null and last_location_update is not null " +
        "and latitude between -90 and 90 and longitude between -180 and 180))")
public class Rider {
    @Id
    private UUID id;

    @MapsId
    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "id")
    private User user;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private RiderAvailability availability = RiderAvailability.OFFLINE;

    @Column(nullable = false)
    private int capacity;

    private Double latitude;
    private Double longitude;

    @Column(name = "last_location_update")
    private Instant lastLocationUpdate;

    protected Rider() {
    }

    public Rider(User user, int capacity) {
        if (user.getRole() != UserRole.RIDER) {
            throw new IllegalArgumentException("Expected a RIDER account");
        }
        this.user = user;
        this.capacity = capacity;
    }

    public String getName() {
        return user.getName();
    }

    public UUID getId() {
        return id;
    }

    public User getUser() {
        return user;
    }

    public RiderAvailability getAvailability() {
        return availability;
    }

    public int getCapacity() {
        return capacity;
    }

    public Double getLatitude() {
        return latitude;
    }

    public Double getLongitude() {
        return longitude;
    }

    public Instant getLastLocationUpdate() {
        return lastLocationUpdate;
    }
}
