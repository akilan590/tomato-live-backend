package com.tomato.live.service;

import com.tomato.live.dto.RiderOffersResponse;
import com.tomato.live.entity.Order;
import com.tomato.live.entity.Rider;
import com.tomato.live.entity.RiderOffer;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.DispatchJobRepository;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.repository.PaymentRepository;
import com.tomato.live.repository.RiderOfferRepository;
import com.tomato.live.repository.RiderRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@Service
public class RiderOfferService {
    private final ApplicationEventPublisher events;
    private final RiderOfferRepository offers;
    private final OrderRepository orders;
    private final RiderRepository riders;
    private final RiderService riderService;
    private final DispatchJobRepository jobs;
    private final PaymentRepository payments;

    public RiderOfferService(RiderOfferRepository offers, OrderRepository orders, RiderRepository riders,
                             RiderService riderService, DispatchJobRepository jobs,
                             ApplicationEventPublisher events, PaymentRepository payments) {
        this.payments = payments;
        this.offers = offers;
        this.orders = orders;
        this.riders = riders;
        this.riderService = riderService;
        this.jobs = jobs;
        this.events = events;
    }

    @Transactional(readOnly = true)
    public RiderOffersResponse list(UUID riderId) {
        Rider rider = riders.findById(riderId).orElseThrow(this::missingRider);
        requireRider(rider);
        return RiderOffersResponse.from(offers.findLiveOffers(riderId));
    }

    @Transactional
    public void accept(UUID riderId, UUID offerId) {
        RiderOffer offer = ownedOffer(riderId, offerId);
        List<Order> members = lockOrders(offer);
        // Serialize all decisions for this rider before counting active assignments.
        Rider rider = lockRider(riderId);
        if (members.stream().anyMatch(order -> !order.awaitingRider() || !payments.existsByOrderId(order.getId()))
                || !riderService.isEligibleForDispatch(riderId, members.size())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Order or rider no longer eligible");
        }
        decide(offerId, riderId, offer.getOrderId(), RiderOffer.Status.ACCEPTED);
        for (Order order : members) {
            order.assignRider(rider);
            offers.closeOtherOffers(order.getId());
            events.publishEvent(new TrackingService.OrderChanged(order.getId()));
        }
    }

    @Transactional
    public void reject(UUID riderId, UUID offerId) {
        RiderOffer offer = ownedOffer(riderId, offerId);
        List<Order> members = lockOrders(offer);
        lockRider(riderId);
        decide(offerId, riderId, offer.getOrderId(), RiderOffer.Status.REJECTED);
        members.forEach(this::requeueIfNeeded);
    }

    @Transactional
    public void expire(UUID offerId) {
        RiderOffer offer = offers.findById(offerId).orElseThrow();
        List<Order> members = lockOrders(offer);
        if (offers.expire(offerId) == 1) {
            members.forEach(this::requeueIfNeeded);
        }
    }

    private RiderOffer ownedOffer(UUID riderId, UUID offerId) {
        RiderOffer offer = offers.findById(offerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Offer not found"));
        if (!offer.getRiderId().equals(riderId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Offer belongs to another rider");
        }
        return offer;
    }

    private List<Order> lockOrders(RiderOffer offer) {
        // Every decision locks the same rows in UUID order, independent of the trip sequence.
        return offer.getOrderIds().stream().sorted()
                .map(id -> orders.findForUpdateById(id).orElseThrow())
                .toList();
    }

    private Rider lockRider(UUID riderId) {
        Rider rider = riders.findForUpdateById(riderId).orElseThrow(this::missingRider);
        requireRider(rider);
        return rider;
    }

    private void requireRider(Rider rider) {
        if (rider.getUser().getRole() != UserRole.RIDER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Rider account required");
        }
    }

    private ResponseStatusException missingRider() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Rider profile not found");
    }

    private void decide(UUID offerId, UUID riderId, UUID orderId, RiderOffer.Status decision) {
        // PostgreSQL checks the deadline after any wait for the order and rider locks.
        if (offers.decide(offerId, riderId, orderId, decision.name()) != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Offer expired or already handled");
        }
    }

    private void requeueIfNeeded(Order order) {
        if (order.awaitingRider() && !offers.existsByOrderIdAndStatus(order.getId(), RiderOffer.Status.PENDING)) {
            jobs.findByOrderId(order.getId()).orElseThrow().requeue();
        }
    }
}
