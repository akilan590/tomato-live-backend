package com.tomato.live.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.entity.RiderOffer;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record RiderOffersResponse(List<Offer> offers) {
    public record Offer(@JsonProperty("offer_id") UUID offerId,
                        @JsonProperty("order_id") UUID orderId,
                        @JsonProperty("order_ids") List<UUID> orderIds,
                        @JsonProperty("expires_at") Instant expiresAt) {
    }

    public static RiderOffersResponse from(List<RiderOffer> offers) {
        return new RiderOffersResponse(offers.stream()
                .map(f -> new Offer(f.getId(), f.getOrderId(), f.getOrderIds(), f.getExpiresAt()))
                .toList());
    }
}
