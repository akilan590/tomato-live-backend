package com.tomato.live.dto;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RiderLocationResponseTest {
    @Test
    void offlineExactlySixtySecondsAfterLastPing() {
        UUID id = UUID.randomUUID();
        Instant ping = Instant.parse("2026-12-24T18:00:00Z");
        Instant cutoff = ping.plusSeconds(60);
        assertThat(RiderLocationResponse.at(id, 0, 0, ping, cutoff.minusMillis(1)).online()).isTrue();
        assertThat(RiderLocationResponse.at(id, 0, 0, ping, cutoff).online()).isFalse();
    }
}
