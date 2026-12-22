package com.tomato.live.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;
import java.util.UUID;

public record PaymentEvent(
        @NotBlank @Pattern(regexp = "[^\\p{Cntrl}]{1,255}") String id,
        @NotBlank String type,
        @Valid @NotNull Data data) {

    public record Data(
            @JsonProperty("order_id") @NotNull UUID orderId,
            @NotNull @Positive @Digits(integer = 10, fraction = 2) BigDecimal amount) {
    }
}
