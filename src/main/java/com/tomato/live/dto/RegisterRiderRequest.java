package com.tomato.live.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record RegisterRiderRequest(
        @NotBlank @Size(max = 120) @Pattern(regexp = "[^\\p{Cntrl}]+") String name,
        @NotBlank @Email @Size(max = 254) String email,
        @NotBlank @Size(min = 12, max = 72) String password,
        @NotBlank @Size(max = 40) @Pattern(regexp = "[\\p{L}][\\p{L}0-9 _-]*") String vehicleType,
        @Positive Integer capacity) {

    @JsonAnySetter
    public void rejectUnknownField(String field, Object value) {
        throw new IllegalArgumentException("Unexpected rider registration field");
    }
}
