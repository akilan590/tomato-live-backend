package com.tomato.live.dto;

import com.tomato.live.entity.RiderLocation;

import java.time.Instant;
import java.util.UUID;

public record RiderLocationResponse(UUID riderId, double latitude, double longitude, Instant updatedAt,
                                    boolean online) {
    public static RiderLocationResponse at(UUID riderId, double latitude, double longitude,
                                           Instant updatedAt, Instant now) {
        boolean online = updatedAt.isAfter(RiderLocation.onlineCutoff(now));
        return new RiderLocationResponse(riderId, latitude, longitude, updatedAt, online);
    }
}
