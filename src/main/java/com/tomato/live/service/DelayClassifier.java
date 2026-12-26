package com.tomato.live.service;

import com.tomato.live.entity.DispatchJob;
import com.tomato.live.entity.OrderStatus;
import com.tomato.live.repository.OrderRepository.TrackingView;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Service
public class DelayClassifier {
    public enum Reason {
        RESTAURANT_PREPARATION_DELAY, RIDER_ASSIGNMENT_DELAY, RIDER_LOCATION_STALE,
        DELIVERY_DELAY, NO_DELAY, INSUFFICIENT_DATA
    }

    private final Duration preparation;
    private final Duration assignment;
    private final Duration locationAge;
    private final Duration delivery;

    public DelayClassifier(@Value("${app.support.preparation}") Duration preparation,
                           @Value("${app.support.assignment}") Duration assignment,
                           @Value("${app.support.location-age}") Duration locationAge,
                           @Value("${app.support.delivery}") Duration delivery) {
        for (Duration threshold : List.of(preparation, assignment, locationAge, delivery)) {
            if (threshold.isNegative() || threshold.isZero()) {
                throw new IllegalArgumentException("Support thresholds must be positive");
            }
        }
        this.preparation = preparation;
        this.assignment = assignment;
        this.locationAge = locationAge;
        this.delivery = delivery;
    }

    public Reason classify(TrackingView order, DispatchJob.Status job, Instant now) {
        OrderStatus status = order.getStatus();
        Duration elapsed = Duration.between(order.getUpdatedAt(), now);
        if (status == OrderStatus.PLACED || status == OrderStatus.CANCELLED || status == OrderStatus.DELIVERED) {
            return Reason.INSUFFICIENT_DATA;
        }
        if (status == OrderStatus.ACCEPTED) {
            return elapsed.compareTo(preparation) >= 0 ? Reason.RESTAURANT_PREPARATION_DELAY : Reason.NO_DELAY;
        }
        if (status == OrderStatus.READY && order.getRiderId() == null) {
            if (job == null) return Reason.INSUFFICIENT_DATA;
            return job == DispatchJob.Status.FAILED || elapsed.compareTo(assignment) >= 0
                    ? Reason.RIDER_ASSIGNMENT_DELAY : Reason.NO_DELAY;
        }
        if (order.getLocationTime() == null) return Reason.INSUFFICIENT_DATA;
        if (!order.getLocationTime().isAfter(now.minus(locationAge))) return Reason.RIDER_LOCATION_STALE;
        if (status == OrderStatus.PICKED_UP && elapsed.compareTo(delivery) >= 0) return Reason.DELIVERY_DELAY;
        return Reason.NO_DELAY;
    }
}
