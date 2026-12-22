package com.tomato.live.service;

import com.tomato.live.dto.PaymentEvent;
import com.tomato.live.entity.Order;
import com.tomato.live.entity.OrderStatus;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.repository.PaymentRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PaymentService {
    private final OrderRepository orders;
    private final PaymentRepository payments;

    public PaymentService(OrderRepository orders, PaymentRepository payments) {
        this.orders = orders;
        this.payments = payments;
    }

    @Transactional
    public void process(PaymentEvent event) {
        if (!"payment.succeeded".equals(event.type())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported payment event type");
        }

        PaymentEvent.Data data = event.data();
        Order order = orders.findForPaymentById(data.orderId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found"));
        if (order.getTotal().compareTo(data.amount()) != 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Payment amount does not match order total");
        }

        // A provider retry can arrive after the restaurant has accepted the order.
        if (payments.existsByEventIdAndOrderIdAndAmount(event.id(), order.getId(), data.amount())) {
            return;
        }
        if (order.getStatus() != OrderStatus.PLACED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only placed orders can receive payment");
        }
        if (payments.recordSuccess(event.id(), order.getId(), data.amount()) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Order already paid or event ID already used");
        }
    }
}
