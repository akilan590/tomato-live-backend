package com.tomato.live.dto;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

public record OrderItemRequest(
        @NotBlank @Size(max = 150) @Pattern(regexp = "[^\\p{Cntrl}]+") String name,
        @NotNull @Positive Integer quantity,
        @NotNull @Positive @Digits(integer = 10, fraction = 2) BigDecimal price) {
}
