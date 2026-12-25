package com.tomato.live.controller;

import com.tomato.live.dto.RiderOffersResponse;
import com.tomato.live.service.RiderOfferService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders/me/offers")
public class RiderOfferController {
    private final RiderOfferService offers;

    public RiderOfferController(RiderOfferService offers) {
        this.offers = offers;
    }

    @GetMapping
    public RiderOffersResponse list(@AuthenticationPrincipal Jwt jwt) {
        return offers.list(UUID.fromString(jwt.getSubject()));
    }

    @PostMapping("/{offerId}/accept")
    public Map<String, String> accept(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID offerId) {
        offers.accept(UUID.fromString(jwt.getSubject()), offerId);
        return Map.of("status", "ACCEPTED");
    }

    @PostMapping("/{offerId}/reject")
    public Map<String, String> reject(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID offerId) {
        offers.reject(UUID.fromString(jwt.getSubject()), offerId);
        return Map.of("status", "REJECTED");
    }
}
