package com.tomato.live.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

@Embeddable
public record DeliveryDestination(
        @Column(name = "delivery_latitude", updatable = false)
        @NotNull @DecimalMin("-90") @DecimalMax("90") Double latitude,
        @Column(name = "delivery_longitude", updatable = false)
        @NotNull @DecimalMin("-180") @DecimalMax("180") Double longitude) {
}
