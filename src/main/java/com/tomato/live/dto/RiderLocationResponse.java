package com.tomato.live.dto;

import java.time.Instant;
import java.util.UUID;

public record RiderLocationResponse(UUID riderId, double latitude, double longitude, Instant updatedAt,
                                    boolean online) {
    private static final long OFFLINE_AFTER_SECONDS = 60;

    public static RiderLocationResponse at(UUID riderId, double latitude, double longitude,
                                           Instant updatedAt, Instant now) {
        boolean online = now.isBefore(updatedAt.plusSeconds(OFFLINE_AFTER_SECONDS));
        return new RiderLocationResponse(riderId, latitude, longitude, updatedAt, online);
    }
}
