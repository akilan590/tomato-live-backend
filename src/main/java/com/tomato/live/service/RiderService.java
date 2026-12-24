package com.tomato.live.service;

import com.tomato.live.dto.RegisterRiderRequest;
import com.tomato.live.dto.RiderResponse;
import com.tomato.live.entity.Rider;
import com.tomato.live.entity.User;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.RiderRepository;
import com.tomato.live.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

@Service
public class RiderService {
    private final RiderRepository riders;
    private final UserRepository users;
    private final AuthService auth;

    public RiderService(RiderRepository riders, UserRepository users, AuthService auth) {
        this.riders = riders;
        this.users = users;
        this.auth = auth;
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
