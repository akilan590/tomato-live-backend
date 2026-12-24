package com.tomato.live.dto;

import com.tomato.live.entity.Rider;

import java.time.Instant;
import java.util.UUID;

public record RiderResponse(UUID id, UserResponse user, String vehicleType, boolean available,
                            boolean active, int capacity, Instant createdAt, Instant updatedAt) {
    public static RiderResponse from(Rider rider) {
        return new RiderResponse(rider.getId(), UserResponse.from(rider.getUser()), rider.getVehicleType(),
                rider.isAvailable(), rider.isActive(), rider.getCapacity(), rider.getCreatedAt(), rider.getUpdatedAt());
    }
}
