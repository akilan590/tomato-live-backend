package com.tomato.live.service;

import com.tomato.live.dto.CreateOrderRequest;
import com.tomato.live.dto.OrderItemRequest;
import com.tomato.live.dto.OrderResponse;
import com.tomato.live.entity.DispatchJob;
import com.tomato.live.entity.Order;
import com.tomato.live.entity.OrderItem;
import com.tomato.live.entity.OrderStatus;
import com.tomato.live.entity.Restaurant;
import com.tomato.live.entity.User;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.DispatchJobRepository;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.repository.PaymentRepository;
import com.tomato.live.repository.RestaurantRepository;
import com.tomato.live.repository.UserRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Service
public class OrderService {
    private static final BigDecimal MAX_TOTAL = new BigDecimal("9999999999.99");
    private final ApplicationEventPublisher events;
    private final UserRepository users;
    private final RestaurantRepository restaurants;
    private final OrderRepository orders;
    private final PaymentRepository payments;
    private final DispatchJobRepository dispatchJobs;
    private final TrackingService tracking;

    public OrderService(UserRepository users, RestaurantRepository restaurants, OrderRepository orders,
                        PaymentRepository payments, DispatchJobRepository dispatchJobs,
                        ApplicationEventPublisher events, TrackingService tracking) {
        this.tracking = tracking;
        this.users = users;
        this.restaurants = restaurants;
        this.orders = orders;
        this.payments = payments;
        this.dispatchJobs = dispatchJobs;
        this.events = events;
    }

    @Transactional(readOnly = true)
    public OrderResponse get(UUID id, UUID actorId, UserRole role) {
        tracking.authorize(id, actorId, role);
        return OrderResponse.from(orders.findById(id).orElseThrow());
    }

    public record Result(OrderResponse order, boolean created) {
    }

    @Transactional
    public Result create(UUID customerId, String key, CreateOrderRequest request) {
        // Lock before looking up the key so a parallel retry sees the first transaction's insert.
        User customer = users.findForUpdateById(customerId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Account not found"));
        if (customer.getRole() != UserRole.CUSTOMER) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Customer account required");
        }

        var existing = orders.findByCustomerIdAndIdempotencyKey(customerId, key);
        if (existing.isPresent()) {
            Order original = existing.get();
            if (!matches(original, request)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key used for a different order");
            }
            return new Result(OrderResponse.from(original), false);
        }

        Restaurant restaurant = restaurants.findById(request.restaurantId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Restaurant not found"));
        Order order = new Order(customer, restaurant, key, request.destination());
        for (OrderItemRequest item : request.items()) {
            order.addItem(item.name().strip(), item.quantity(), item.price());
        }
        if (order.getTotal().compareTo(MAX_TOTAL) > 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Order total exceeds the supported limit");
        }
        orders.saveAndFlush(order);
        return new Result(OrderResponse.from(order), true);
    }

    @Transactional
    public OrderResponse updateStatus(UUID orderId, UUID actorId, UserRole role, OrderStatus next) {
        User actor = users.findById(actorId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Account not found"));
        if (actor.getRole() != role) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Account role changed. Sign in again");
        }
        Order order = orders.findById(orderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found"));
        if (!canUpdate(order, actorId, role, next)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to update this order");
        }
        if (order.getStatus() == OrderStatus.PLACED && next == OrderStatus.ACCEPTED
                && !payments.existsByOrderId(orderId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Payment required before acceptance");
        }
        if (!order.tryTransitionTo(next, role)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Cannot change order from " + order.getStatus() + " to " + next + " as " + role);
        }
        // Check the version and populate updatedAt before mapping the response.
        orders.flush();
        if (next == OrderStatus.READY) {
            dispatchJobs.save(new DispatchJob(order));
        }
        events.publishEvent(new TrackingService.OrderChanged(orderId));
        return OrderResponse.from(order);
    }

    private boolean canUpdate(Order order, UUID actorId, UserRole role, OrderStatus next) {
        return switch (role) {
            case CUSTOMER -> order.getCustomer().getId().equals(actorId) && next == OrderStatus.CANCELLED;
            case RESTAURANT -> order.getRestaurant().getId().equals(actorId)
                    && (next == OrderStatus.ACCEPTED || next == OrderStatus.READY || next == OrderStatus.CANCELLED);
            case RIDER -> order.getRider() != null && order.getRider().getId().equals(actorId)
                    && (next == OrderStatus.PICKED_UP || next == OrderStatus.DELIVERED);
            case ADMIN -> true;
        };
    }

    private boolean matches(Order order, CreateOrderRequest request) {
        if (!java.util.Objects.equals(order.getDestination(), request.destination())) {
            return false;
        }
        List<OrderItem> items = order.getItems();
        if (!order.getRestaurant().getId().equals(request.restaurantId()) || items.size() != request.items().size()) {
            return false;
        }
        for (int i = 0; i < items.size(); i++) {
            OrderItem saved = items.get(i);
            OrderItemRequest input = request.items().get(i);
            if (!saved.getItemName().equals(input.name().strip())
                    || saved.getQuantity() != input.quantity()
                    || saved.getPrice().compareTo(input.price()) != 0) {
                return false;
            }
        }
        return true;
    }
}
