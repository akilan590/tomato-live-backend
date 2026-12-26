package com.tomato.live.service;

import com.tomato.live.dto.TrackingResponse;
import com.tomato.live.dto.TrackingResponse.RiderPosition;
import com.tomato.live.entity.DispatchJob;
import com.tomato.live.entity.OrderStatus;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.DispatchJobRepository;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.repository.UserRepository;
import com.tomato.live.service.DelayClassifier.Reason;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.UUID;

@Service
public class SupportService {
    public record Answer(String answer, UUID orderId, OrderStatus orderStatus, RiderPosition rider,
                         Instant locationUpdatedAt, Integer etaMinutes, String etaDestination) {}

    private final UserRepository users;
    private final OrderRepository orders;
    private final DispatchJobRepository jobs;
    private final TrackingService tracking;
    private final DelayClassifier classifier;

    public SupportService(UserRepository users, OrderRepository orders, DispatchJobRepository jobs,
                          TrackingService tracking, DelayClassifier classifier) {
        this.users = users;
        this.orders = orders;
        this.jobs = jobs;
        this.tracking = tracking;
        this.classifier = classifier;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Answer answer(UUID customerId, SupportRouter.Lookup lookup) {
        var customer = users.findById(customerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Account not found"));
        if (customer.getRole() != UserRole.CUSTOMER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Customer account required");
        }
        UUID id = orders.latestRelevantId(customerId).orElse(null);
        if (id == null) {
            return new Answer("No orders were found for your account.", null, null, null, null, null, null);
        }
        var order = orders.findTrackingView(id).orElseThrow();
        TrackingResponse snapshot = tracking.snapshot(id, order);
        DispatchJob.Status job = null;
        if (order.getStatus() == OrderStatus.READY && order.getRiderId() == null) {
            job = jobs.findByOrderId(id).map(DispatchJob::getStatus).orElse(null);
        }
        Reason reason = classifier.classify(order, job, Instant.now());
        boolean stale = reason == Reason.RIDER_LOCATION_STALE;
        Integer eta = stale ? null : snapshot.etaMinutes();
        String answer = progress(snapshot);
        if (lookup == SupportRouter.Lookup.DELAY) {
            answer += " " + explain(reason);
        } else if (stale) {
            answer += " " + explain(reason);
        }
        if (!snapshot.finished()) {
            if (order.getLocationTime() == null) answer += " Rider location is unavailable.";
            if (eta == null) {
                answer += " ETA is unavailable.";
            } else if (snapshot.orderStatus() == OrderStatus.PICKED_UP) {
                answer += " Estimated time to delivery is " + eta + " min.";
            } else {
                answer += " Estimated time to the restaurant is " + eta + " min.";
            }
        }
        return new Answer(answer, id, order.getStatus(), snapshot.rider(),
                snapshot.finished() ? null : order.getLocationTime(), eta, eta == null ? null : snapshot.etaDestination());
    }

    private String progress(TrackingResponse order) {
        return switch (order.orderStatus()) {
            case PLACED -> "Your order has been placed and is awaiting restaurant acceptance.";
            case ACCEPTED -> "The restaurant accepted your order and has not marked it ready yet.";
            case READY -> order.rider() == null ? "Your order is ready and awaiting a rider."
                    : "Your order is ready and a rider has been assigned.";
            case PICKED_UP -> "Your rider has picked up your order.";
            case DELIVERED -> "Your order was delivered. Live tracking has ended.";
            case CANCELLED -> "Your order was cancelled. Live tracking has ended.";
        };
    }

    private String explain(Reason reason) {
        return switch (reason) {
            case RESTAURANT_PREPARATION_DELAY -> "Preparation has exceeded the configured time window.";
            case RIDER_ASSIGNMENT_DELAY -> "Rider assignment is taking longer than expected. The cause is unconfirmed.";
            case RIDER_LOCATION_STALE -> "The last reported rider position is outdated. It cannot confirm a delay.";
            case DELIVERY_DELAY -> "Time since pickup has exceeded the delivery window. The cause is unconfirmed.";
            case NO_DELAY -> "The available updates do not indicate a delay.";
            case INSUFFICIENT_DATA -> "There is not enough information to confirm a delay.";
        };
    }
}
