package com.tomato.live.service;

import com.tomato.live.entity.DeliveryDestination;
import com.tomato.live.entity.Order;
import com.tomato.live.entity.Restaurant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
public class BatchPlanner {
    public record Route(Order first, Order second) {}

    private final int maxSize;
    private final double pickupKm;
    private final double deliveryKm;
    private final double detourKm;

    public BatchPlanner(@Value("${app.batch.max-size}") int maxSize,
                        @Value("${app.batch.pickup-km}") double pickupKm,
                        @Value("${app.batch.delivery-km}") double deliveryKm,
                        @Value("${app.batch.detour-km}") double detourKm) {
        if (maxSize < 1 || maxSize > 2 || pickupKm < 0 || deliveryKm < 0 || detourKm < 0
                || !Double.isFinite(pickupKm + deliveryKm + detourKm)) {
            throw new IllegalArgumentException("Batch size must be 1 or 2 and distances finite and nonnegative");
        }
        this.maxSize = maxSize;
        this.pickupKm = pickupKm;
        this.deliveryKm = deliveryKm;
        this.detourKm = detourKm;
    }

    boolean canPair(Order order) {
        return maxSize == 2 && order.awaitingRider() && order.getDestination() != null;
    }

    Optional<Route> plan(Order a, Order b) {
        if (!canPair(a) || !canPair(b)) return Optional.empty();
        Restaurant ra = a.getRestaurant();
        Restaurant rb = b.getRestaurant();
        DeliveryDestination da = a.getDestination();
        DeliveryDestination db = b.getDestination();
        double pickups = Geo.distanceKm(ra.getLatitude(), ra.getLongitude(), rb.getLatitude(), rb.getLongitude());
        double deliveries = Geo.distanceKm(da.latitude(), da.longitude(), db.latitude(), db.longitude());
        if (pickups > pickupKm || deliveries > deliveryKm) return Optional.empty();

        // Both sequences deliver in pickup order. Only the middle leg differs.
        double separate = leg(ra, da) + leg(rb, db);
        double ab = pickups + leg(rb, da) + deliveries;
        double ba = pickups + leg(ra, db) + deliveries;
        if (Math.min(ab, ba) > separate + detourKm) return Optional.empty();
        return Optional.of(ab <= ba ? new Route(a, b) : new Route(b, a));
    }

    private double leg(Restaurant restaurant, DeliveryDestination destination) {
        return Geo.distanceKm(restaurant.getLatitude(), restaurant.getLongitude(),
                destination.latitude(), destination.longitude());
    }
}
