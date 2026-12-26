package com.tomato.live.controller;

import com.tomato.live.dto.RegisterRiderRequest;
import com.tomato.live.dto.RiderLocationResponse;
import com.tomato.live.dto.RiderResponse;
import com.tomato.live.dto.UpdateAvailabilityRequest;
import com.tomato.live.dto.UpdateLocationRequest;
import com.tomato.live.entity.UserRole;
import com.tomato.live.service.RiderService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/riders")
public class RiderController {
    private final RiderService riders;

    public RiderController(RiderService riders) {
        this.riders = riders;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RiderResponse register(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody RegisterRiderRequest request) {
        return riders.register(UUID.fromString(jwt.getSubject()), request);
    }

    @GetMapping("/me")
    public RiderResponse me(@AuthenticationPrincipal Jwt jwt) {
        return riders.profile(UUID.fromString(jwt.getSubject()));
    }

    @GetMapping("/{id}")
    public RiderResponse byId(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return riders.adminProfile(UUID.fromString(jwt.getSubject()), id);
    }

    @PatchMapping("/me/availability")
    public RiderResponse updateAvailability(@AuthenticationPrincipal Jwt jwt,
                                            @RequestBody UpdateAvailabilityRequest request) {
        return riders.updateAvailability(UUID.fromString(jwt.getSubject()), request.available());
    }

    @PostMapping({"/me/location", "/{id}/location"})
    public RiderLocationResponse updateLocation(@AuthenticationPrincipal Jwt jwt, @PathVariable(required = false) UUID id,
                                                @Valid @RequestBody UpdateLocationRequest request) {
        return riders.updateLocation(ownId(jwt, id), request);
    }

    static UUID ownId(Jwt jwt, UUID id) {
        UUID actor = UUID.fromString(jwt.getSubject());
        if (id != null && !id.equals(actor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Rider ID mismatch");
        }
        return actor;
    }

    @GetMapping("/{id}/location")
    public RiderLocationResponse location(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        UserRole role = UserRole.valueOf(jwt.getClaimAsString("role"));
        return riders.location(UUID.fromString(jwt.getSubject()), role, id);
    }
}
