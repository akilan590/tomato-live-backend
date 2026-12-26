package com.tomato.live.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.entity.Restaurant;
import com.tomato.live.entity.Rider;
import com.tomato.live.entity.User;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.RestaurantRepository;
import com.tomato.live.repository.RiderLocationRepository;
import com.tomato.live.repository.RiderRepository;
import com.tomato.live.repository.UserRepository;
import com.tomato.live.security.JwtService;
import jakarta.validation.constraints.*;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name = "app.eval.enabled", havingValue = "true")
public class EvaluationController {
    public record Near(@NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
                       @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}
    public record Request(@NotNull @Min(0) @Max(100) Integer riders,
                          @NotNull @Min(0) @Max(100) Integer restaurants,
                          @NotNull @Min(0) @Max(100) Integer customers,
                          @NotNull @Valid Near near,
                          @JsonProperty("rider_capacity") @NotNull @Min(1) @Max(100) Integer capacity) {}
    public record Actor(UUID id, String token) {}
    public record Courier(UUID id, String token, int capacity) {}
    public record Actors(List<Courier> riders, List<Actor> restaurants, List<Actor> customers) {}

    private final UserRepository users;
    private final RestaurantRepository restaurants;
    private final RiderRepository riders;
    private final RiderLocationRepository locations;
    private final JwtService jwt;
    private final String unusedPassword;

    public EvaluationController(UserRepository users, RestaurantRepository restaurants, RiderRepository riders,
                                RiderLocationRepository locations, JwtService jwt, PasswordEncoder encoder) {
        this.users = users;
        this.restaurants = restaurants;
        this.riders = riders;
        this.locations = locations;
        this.jwt = jwt;
        this.unusedPassword = encoder.encode(UUID.randomUUID().toString());
    }

    @PostMapping("/api/eval/actors")
    @Transactional
    public Actors create(@Valid @RequestBody Request request) {
        if (request.riders() + request.restaurants() + request.customers() == 0) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Request at least one actor");
        }
        var result = new Actors(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        Near near = request.near();
        for (int i = 0; i < request.restaurants(); i++) {
            User owner = account(UserRole.RESTAURANT);
            restaurants.save(new Restaurant(owner, "Evaluation kitchen", near.lat(), near.lng()));
            result.restaurants().add(new Actor(owner.getId(), jwt.issue(owner)));
        }
        for (int i = 0; i < request.customers(); i++) {
            User customer = account(UserRole.CUSTOMER);
            result.customers().add(new Actor(customer.getId(), jwt.issue(customer)));
        }
        for (int i = 0; i < request.riders(); i++) {
            User user = account(UserRole.RIDER);
            Rider rider = new Rider(user, request.capacity());
            rider.setAvailable(true);
            riders.saveAndFlush(rider);
            double offset = (near.lat() > 0 ? -1 : 1) * i * 0.0001;
            locations.saveLatest(user.getId(), near.lat() + offset, near.lng(), Instant.now());
            result.riders().add(new Courier(user.getId(), jwt.issue(user), rider.getCapacity()));
        }
        return result;
    }

    private User account(UserRole role) {
        return users.save(new User("Evaluation " + role, UUID.randomUUID() + "@example.invalid", unusedPassword, role));
    }
}
