package com.tomato.live.controller;

import com.tomato.live.dto.CreateOrderRequest;
import com.tomato.live.dto.OrderResponse;
import com.tomato.live.dto.UpdateOrderStatusRequest;
import com.tomato.live.entity.UserRole;
import com.tomato.live.service.OrderService;
import com.tomato.live.service.TrackingStreams;
import jakarta.validation.Valid;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
public class OrderController {
    private final OrderService orders;
    private final TrackingStreams tracking;

    public OrderController(OrderService orders, TrackingStreams tracking) {
        this.orders = orders;
        this.tracking = tracking;
    }

    @GetMapping(value = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter track(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        return tracking.subscribe(id, UUID.fromString(jwt.getSubject()),
                UserRole.valueOf(jwt.getClaimAsString("role")), jwt.getExpiresAt());
    }

    @PostMapping("/api/orders")
    public ResponseEntity<OrderResponse> create(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @Valid @RequestBody CreateOrderRequest request) {
        if (key == null || !key.matches("[!-~]{1,128}") || key.contains(",")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing or invalid Idempotency-Key");
        }
        var result = orders.create(UUID.fromString(jwt.getSubject()), key, request);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.order());
    }

    @PostMapping("/api/orders/{id}/status")
    public OrderResponse updateStatus(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt,
                                      @Valid @RequestBody UpdateOrderStatusRequest request) {
        UUID actorId = UUID.fromString(jwt.getSubject());
        UserRole role = UserRole.valueOf(jwt.getClaimAsString("role"));
        return orders.updateStatus(id, actorId, role, request.status());
    }
}
