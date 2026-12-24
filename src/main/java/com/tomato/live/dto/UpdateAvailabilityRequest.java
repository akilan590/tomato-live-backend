package com.tomato.live.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.databind.JsonNode;

public record UpdateAvailabilityRequest(boolean available) {
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static UpdateAvailabilityRequest from(JsonNode body) {
        if (!body.isObject() || body.size() != 1 || !body.path("available").isBoolean()) {
            throw new IllegalArgumentException("Expected only a boolean available field");
        }
        return new UpdateAvailabilityRequest(body.get("available").booleanValue());
    }
}
