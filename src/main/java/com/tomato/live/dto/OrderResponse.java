package com.tomato.live.dto;

import com.tomato.live.entity.Order;
import com.tomato.live.entity.OrderItem;
import com.tomato.live.entity.OrderStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderResponse(UUID id, UUID customerId, UUID restaurantId, UUID riderId,
                            List<Item> items, OrderStatus status, BigDecimal total,
                            Instant createdAt, Instant updatedAt) {
    public record Item(UUID id, String name, int quantity, BigDecimal price, BigDecimal subtotal) {
        static Item from(OrderItem item) {
            return new Item(item.getId(), item.getItemName(), item.getQuantity(),
                    item.getPrice(), item.getSubtotal());
        }
    }

    public static OrderResponse from(Order order) {
        UUID riderId = order.getRider() == null ? null : order.getRider().getId();
        List<Item> items = order.getItems().stream().map(Item::from).toList();
        return new OrderResponse(order.getId(), order.getCustomer().getId(), order.getRestaurant().getId(),
                riderId, items, order.getStatus(), order.getTotal(), order.getCreatedAt(), order.getUpdatedAt());
    }
}
