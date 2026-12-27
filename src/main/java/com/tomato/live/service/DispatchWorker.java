package com.tomato.live.service;

import com.tomato.live.entity.DispatchJob;
import com.tomato.live.entity.Order;
import com.tomato.live.entity.Restaurant;
import com.tomato.live.entity.RiderLocation;
import com.tomato.live.entity.RiderOffer;
import com.tomato.live.repository.DispatchJobRepository;
import com.tomato.live.repository.PaymentRepository;
import com.tomato.live.repository.RiderLocationRepository;
import com.tomato.live.repository.RiderOfferRepository;
import com.tomato.live.repository.RiderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

@Component
public class DispatchWorker {
    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);
    private final DispatchJobRepository jobs;
    private final RiderLocationRepository locations;
    private final RiderRepository riders;
    private final RiderService riderService;
    private final RiderOfferRepository offers;
    private final RiderOfferService offerService;
    private final TransactionTemplate transaction;
    private final double radiusKm;
    private final BatchPlanner planner;
    private final PaymentRepository payments;
    private volatile Instant nextCheck = Instant.EPOCH;

    @Value("${app.dispatch.idle-check:PT0S}")
    private Duration idleCheck;

    public DispatchWorker(DispatchJobRepository jobs, RiderLocationRepository locations,
                          RiderRepository riders, RiderService riderService, RiderOfferRepository offers,
                          RiderOfferService offerService, TransactionTemplate transaction,
                          @Value("${app.dispatch.radius-km}") double radiusKm,
                          BatchPlanner planner, PaymentRepository payments) {
        this.planner = planner;
        this.payments = payments;
        if (!Double.isFinite(radiusKm) || radiusKm <= 0) {
            throw new IllegalArgumentException("Dispatch radius must be positive and finite");
        }
        this.jobs = jobs;
        this.locations = locations;
        this.riders = riders;
        this.riderService = riderService;
        this.offers = offers;
        this.offerService = offerService;
        this.transaction = transaction;
        this.radiusKm = radiusKm;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.poll-ms}", initialDelayString = "${app.dispatch.initial-delay-ms:0}")
    public void scheduledPoll() {
        if (Instant.now().isBefore(nextCheck)) return;
        poll();
        if (!idleCheck.isZero()) {
            // Set the deadline first so a concurrent commit can always wake the next tick.
            nextCheck = Instant.now().plus(idleCheck);
            try {
                if (jobs.hasPendingWork()) nextCheck = Instant.EPOCH;
            } catch (RuntimeException failure) {
                nextCheck = Instant.EPOCH;
                throw failure;
            }
        }
    }

    @TransactionalEventListener
    public void wake(TrackingService.OrderChanged change) {
        nextCheck = Instant.EPOCH;
    }

    public void poll() {
        for (UUID offerId : offers.findExpiredIds()) {
            try {
                offerService.expire(offerId);
            } catch (RuntimeException ex) {
                log.error("Could not expire offer {}", offerId, ex);
            }
        }
        for (UUID id : jobs.findDueIds(Instant.now())) {
            try {
                transaction.executeWithoutResult(tx -> jobs.lockDueJob(id, Instant.now()).ifPresent(this::process));
            } catch (RuntimeException ex) {
                log.error("Dispatch job {} rolled back", id, ex);
                recordFailure(id);
            }
        }
    }

    private void process(DispatchJob job) {
        job.start();
        Order order = job.getOrder();
        if (!order.awaitingRider() || !payments.existsByOrderId(order.getId())
                || offers.existsByOrderIdAndStatus(order.getId(), RiderOffer.Status.PENDING)) {
            job.complete();
            log.info("Skipping order {} because it no longer needs dispatch", order.getId());
            return;
        }

        Set<UUID> previous = offers.previousRiders(order.getId());
        if (planner.canPair(order) && tryBatch(order, previous)) {
            job.complete();
            return;
        }
        if (offer(order, null, previous)) {
            job.complete();
            return;
        }
        job.retry();
        log.info("No eligible rider for order {} on attempt {}. Job {}",
                order.getId(), job.getAttempts(), job.getStatus());
    }

    private boolean tryBatch(Order order, Set<UUID> previous) {
        Restaurant pickup = order.getRestaurant();
        var candidates = jobs.findBatchCandidates(order.getId(), Instant.now(), pickup.getLatitude(), pickup.getLongitude());
        for (UUID jobId : candidates) {
            // Both job and order are locked with SKIP LOCKED. Never wait on another worker's pair.
            DispatchJob partner = jobs.lockDueJob(jobId, Instant.now()).orElse(null);
            if (partner == null) continue;
            Order other = partner.getOrder();
            var route = planner.plan(order, other);
            if (route.isEmpty() || offers.existsByOrderIdAndStatus(other.getId(), RiderOffer.Status.PENDING)
                    || !payments.existsByOrderId(other.getId())) {
                continue;
            }

            Set<UUID> excluded = new HashSet<>(previous);
            excluded.addAll(offers.previousRiders(other.getId()));
            // Try one compatible pair per job before falling back to a single offer.
            if (!offer(route.get().first(), route.get().second(), excluded)) return false;
            partner.start();
            partner.complete();
            return true;
        }
        return false;
    }

    private boolean offer(Order order, Order second, Set<UUID> previous) {
        Restaurant restaurant = order.getRestaurant();
        int slots = second == null ? 1 : 2;
        var candidates = locations.findNearby(restaurant.getLatitude(), restaurant.getLongitude(),
                radiusKm, RiderLocation.onlineCutoff(Instant.now()), slots);
        for (UUID riderId : candidates) {
            if (!previous.contains(riderId) && riderService.isEligibleForDispatch(riderId, slots)) {
                offers.save(new RiderOffer(order, second, riders.getReferenceById(riderId)));
                log.info("Creating offer for order {} and rider {}", order.getId(), riderId);
                return true;
            }
        }
        return false;
    }

    private void recordFailure(UUID id) {
        // The failed transaction rolled back the attempt counter along with any offer.
        try {
            transaction.executeWithoutResult(tx -> jobs.lockDueJob(id, Instant.now()).ifPresent(job -> {
                job.start();
                job.retry();
                log.warn("Dispatch job {} is {} after {} attempts", id, job.getStatus(), job.getAttempts());
            }));
        } catch (RuntimeException ex) {
            log.error("Could not record failure for job {}. A later poll can retry it", id, ex);
        }
    }
}
