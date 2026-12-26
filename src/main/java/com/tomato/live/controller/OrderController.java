package com.tomato.live.controller;

import com.tomato.live.dto.CreateOrderRequest;
import com.tomato.live.dto.OrderResponse;
import com.tomato.live.dto.TrackingResponse;
import com.tomato.live.dto.UpdateOrderStatusRequest;
import com.tomato.live.entity.UserRole;
import com.tomato.live.service.OrderService;
import com.tomato.live.service.TrackingStreams;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.UUID;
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

@RestController
public class OrderController {
    private final OrderService orders;
    private final TrackingStreams tracking;

    public OrderController(OrderService orders, TrackingStreams tracking) {
        this.orders = orders;
        this.tracking = tracking;
    }

    @GetMapping("/api/orders/{id}")
    public OrderResponse get(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        return orders.get(id, UUID.fromString(jwt.getSubject()), UserRole.valueOf(jwt.getClaimAsString("role")));
    }

    @Operation(summary = "Stream order tracking",
            description = "Initial tracking snapshot followed by committed updates. Heartbeats every 15 seconds.",
            responses = @ApiResponse(responseCode = "200",
                    content = @Content(mediaType = "text/event-stream",
                            schema = @Schema(implementation = TrackingResponse.class))))
    @GetMapping(value = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter track(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        return tracking.subscribe(id, UUID.fromString(jwt.getSubject()),
                UserRole.valueOf(jwt.getClaimAsString("role")), jwt.getExpiresAt());
    }

    @Operation(summary = "Create a customer order or replay the same request",
            responses = @ApiResponse(responseCode = "201", description = "Order created",
                    content = @Content(schema = @Schema(implementation = OrderResponse.class))))
    @PostMapping("/api/orders")
    public ResponseEntity<OrderResponse> create(
            @AuthenticationPrincipal Jwt jwt,
            @io.swagger.v3.oas.annotations.Parameter(required = true, description = "Unique per customer, 1–128 printable characters")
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
