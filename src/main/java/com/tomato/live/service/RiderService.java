package com.tomato.live.service;

import com.tomato.live.dto.RegisterRiderRequest;
import com.tomato.live.dto.RiderLocationResponse;
import com.tomato.live.dto.RiderResponse;
import com.tomato.live.dto.UpdateLocationRequest;
import com.tomato.live.entity.OrderStatus;
import com.tomato.live.entity.Rider;
import com.tomato.live.entity.RiderLocation;
import com.tomato.live.entity.User;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.repository.RiderLocationRepository;
import com.tomato.live.repository.RiderRepository;
import com.tomato.live.repository.UserRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@Service
public class RiderService {
    private final ApplicationEventPublisher events;
    private final RiderRepository riders;
    private final RiderLocationRepository locations;
    private final OrderRepository orders;
    private final UserRepository users;
    private final AuthService auth;

    public RiderService(RiderRepository riders, UserRepository users, AuthService auth,
                        RiderLocationRepository locations, OrderRepository orders,
                        ApplicationEventPublisher events) {
        this.riders = riders;
        this.locations = locations;
        this.orders = orders;
        this.users = users;
        this.auth = auth;
        this.events = events;
    }

    @Transactional
    public RiderResponse register(UUID adminId, RegisterRiderRequest request) {
        requireAdmin(adminId);
        User account = auth.createAccount(request.name(), request.email(), request.password(), UserRole.RIDER);
        Rider rider = new Rider(account, request.vehicleType().strip(), request.capacity());
        return RiderResponse.from(riders.saveAndFlush(rider));
    }

    @Transactional(readOnly = true)
    public RiderResponse adminProfile(UUID adminId, UUID riderId) {
        requireAdmin(adminId);
        return profile(riderId);
    }

    @Transactional(readOnly = true)
    public RiderResponse profile(UUID riderId) {
        Rider rider = riders.findById(riderId).orElseThrow(this::notFound);
        checkRiderRole(rider);
        return RiderResponse.from(rider);
    }

    @Transactional
    public RiderResponse updateAvailability(UUID riderId, boolean available) {
        Rider rider = riders.findForUpdateById(riderId).orElseThrow(this::notFound);
        checkRiderRole(rider);
        if (available && !rider.isActive()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Inactive riders cannot become available");
        }
        rider.setAvailable(available);
        riders.flush();
        return RiderResponse.from(rider);
    }

    // This check does not reserve capacity. Assignment must recheck it atomically.
    @Transactional(readOnly = true)
    public boolean isEligibleForDispatch(UUID riderId) {
        return isEligibleForDispatch(riderId, 1);
    }

    @Transactional(readOnly = true)
    public boolean isEligibleForDispatch(UUID riderId, int slots) {
        if (slots < 1 || slots > 2) return false;
        Rider rider = riders.findById(riderId).orElse(null);
        if (rider == null || !rider.isActive() || !rider.isAvailable()) {
            return false;
        }
        Instant cutoff = RiderLocation.onlineCutoff(Instant.now());
        return locations.existsByIdAndUpdatedAtAfter(riderId, cutoff) && hasRemainingCapacity(rider, slots);
    }

    private boolean hasRemainingCapacity(Rider rider, int slots) {
        long activeOrders = orders.countByRiderIdAndStatusNotIn(rider.getId(),
                List.of(OrderStatus.DELIVERED, OrderStatus.CANCELLED));
        return activeOrders + slots <= rider.getCapacity();
    }

    @Transactional
    public RiderLocationResponse updateLocation(UUID riderId, UpdateLocationRequest request) {
        Rider rider = riders.findForUpdateById(riderId).orElseThrow(this::notFound);
        checkRiderRole(rider);
        if (!rider.isActive()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Inactive riders cannot update their location");
        }

        Instant updatedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        locations.saveLatest(riderId, request.latitude(), request.longitude(), updatedAt);
        events.publishEvent(new TrackingService.LocationChanged(riderId));
        return RiderLocationResponse.at(riderId, request.latitude(), request.longitude(), updatedAt, Instant.now());
    }

    @Transactional(readOnly = true)
    public RiderLocationResponse location(UUID actorId, UserRole role, UUID riderId) {
        if (role == UserRole.ADMIN) {
            requireAdmin(actorId);
        } else if (role == UserRole.RIDER && actorId.equals(riderId)) {
            checkRiderRole(riders.findById(actorId).orElseThrow(this::notFound));
        } else {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot access another rider's location");
        }

        RiderLocation latest = locations.findById(riderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Rider location not found"));
        return RiderLocationResponse.at(latest.getId(), latest.getLatitude(), latest.getLongitude(),
                latest.getUpdatedAt(), Instant.now());
    }

    private void requireAdmin(UUID adminId) {
        User admin = users.findById(adminId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Account not found"));
        if (admin.getRole() != UserRole.ADMIN) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admin access required");
        }
    }

    private void checkRiderRole(Rider rider) {
        if (rider.getUser().getRole() != UserRole.RIDER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Rider access required");
        }
    }

    private ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Rider profile not found");
    }
}
