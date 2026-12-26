package com.tomato.live.service;

import com.tomato.live.dto.TrackingResponse;
import com.tomato.live.dto.TrackingResponse.RiderPosition;
import com.tomato.live.entity.OrderStatus;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.repository.OrderRepository.TrackingView;
import com.tomato.live.repository.UserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.UUID;

@Service
public class TrackingService {
    public record OrderChanged(UUID orderId) {}
    public record LocationChanged(UUID riderId) {}

    private final OrderRepository orders;
    private final UserRepository users;
    private final double speedKmh;

    public TrackingService(OrderRepository orders, UserRepository users,
                           @Value("${app.tracking.speed-kmh}") double speedKmh) {
        if (!Double.isFinite(speedKmh) || speedKmh <= 0) {
            throw new IllegalArgumentException("Tracking speed must be positive and finite");
        }
        this.orders = orders;
        this.users = users;
        this.speedKmh = speedKmh;
    }

    public void authorize(UUID orderId, UUID actorId, UserRole role) {
        var actor = users.findById(actorId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Account not found"));
        TrackingView order = orders.findTrackingView(orderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found"));
        boolean allowed = switch (role) {
            case CUSTOMER -> actorId.equals(order.getCustomerId());
            case RESTAURANT -> actorId.equals(order.getRestaurantId());
            case RIDER -> actorId.equals(order.getRiderId());
            case ADMIN -> true;
        };
        if (actor.getRole() != role || !allowed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot track this order");
        }
    }

    public TrackingResponse snapshot(UUID id) {
        return snapshot(id, orders.findTrackingView(id).orElseThrow());
    }

    TrackingResponse snapshot(UUID id, TrackingView order) {
        OrderStatus status = order.getStatus();
        boolean finished = status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
        Instant updated = order.getUpdatedAt();
        RiderPosition rider = null;
        Integer eta = null;
        String target = null;
        if (order.getRiderId() != null) {
            rider = new RiderPosition(order.getRiderId(), null, null);
            if (!finished && order.getLocationTime() != null) {
                rider = new RiderPosition(order.getRiderId(), order.getLatitude(), order.getLongitude());
                if (order.getLocationTime().isAfter(updated)) {
                    updated = order.getLocationTime();
                }
                if (status == OrderStatus.READY) {
                    target = "RESTAURANT";
                    eta = travelMinutes(order, order.getRestaurantLatitude(), order.getRestaurantLongitude());
                } else if (status == OrderStatus.PICKED_UP && order.getDeliveryLatitude() != null
                        && order.getDeliveryLongitude() != null) {
                    target = "CUSTOMER";
                    eta = travelMinutes(order, order.getDeliveryLatitude(), order.getDeliveryLongitude());
                }
            }
        }
        return new TrackingResponse(id, status, rider, eta, target, updated);
    }

    private int travelMinutes(TrackingView order, double latitude, double longitude) {
        double lat = Math.toRadians(order.getLatitude());
        double destination = Math.toRadians(latitude);
        double deltaLon = Math.toRadians(longitude - order.getLongitude());
        double a = Math.pow(Math.sin((destination - lat) / 2), 2)
                + Math.cos(lat) * Math.cos(destination) * Math.pow(Math.sin(deltaLon / 2), 2);
        double distanceKm = 2 * 6371 * Math.asin(Math.sqrt(Math.min(1, a)));
        return (int) Math.ceil(distanceKm * 60 / speedKmh);
    }
}
