package com.tomato.live.dto;

import com.tomato.live.entity.OrderStatus;

import java.time.Instant;
import java.util.UUID;

public record TrackingResponse(UUID orderId, OrderStatus orderStatus, RiderPosition rider,
                               Integer etaMinutes, String etaDestination, Instant updatedAt) {
    public record RiderPosition(UUID id, Double latitude, Double longitude) {
    }

    public boolean finished() {
        return orderStatus == OrderStatus.DELIVERED || orderStatus == OrderStatus.CANCELLED;
    }
}
