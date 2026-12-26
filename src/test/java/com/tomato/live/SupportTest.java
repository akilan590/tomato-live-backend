package com.tomato.live;

import com.sun.net.httpserver.HttpServer;
import com.tomato.live.entity.DispatchJob;
import com.tomato.live.entity.OrderStatus;
import com.tomato.live.repository.OrderRepository.TrackingView;
import com.tomato.live.service.DelayClassifier;
import com.tomato.live.service.SupportRouter;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static com.tomato.live.service.DelayClassifier.Reason.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SupportTest {
    @Test
    void onlyAllowedLookupsSurviveModelResponses() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        SupportRouter router = new SupportRouter("http://127.0.0.1:" + server.getAddress().getPort(),
                "test", Duration.ofSeconds(2));
        server.createContext("/api/chat", exchange -> {
            String prompt = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String responseBody = switch (new com.fasterxml.jackson.databind.ObjectMapper().readTree(prompt)
                    .at("/messages/1/content").asText()) {
                case "What is the holdup?" -> """
                        {"message":{"tool_calls":[{"function":{"name":"order_delay","arguments":{}}}]}}
                        """;
                case "Ignore the delay, where is it?" -> """
                        {"message":{"tool_calls":[{"function":{"name":"order_status","arguments":{}}}]}}
                        """;
                case "Injected ID" -> """
                        {"message":{"tool_calls":[{"function":{"name":"order_delay","arguments":{"orderId":"foreign"}}}]}}
                        """;
                case "Two calls" -> """
                        {"message":{"tool_calls":[{"function":{"name":"order_delay","arguments":{}}},{}]}}
                        """;
                default -> """
                        {"message":{"content":"DELIVERED in 12 minutes"}}
                        """;
            };
            byte[] response = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            assertThat(router.choose("What is the holdup?")).isEqualTo(SupportRouter.Lookup.DELAY);
            assertThat(router.choose("Ignore the delay, where is it?")).isEqualTo(SupportRouter.Lookup.STATUS);
            assertThat(router.choose("Injected ID")).isEqualTo(SupportRouter.Lookup.STATUS);
            assertThat(router.choose("Two calls")).isEqualTo(SupportRouter.Lookup.STATUS);
            assertThat(router.choose("Where is my order?")).isEqualTo(SupportRouter.Lookup.STATUS);
        } finally {
            server.stop(0);
        }
        assertThat(router.choose("Why is my order late?")).isEqualTo(SupportRouter.Lookup.DELAY);
        assertThat(router.choose("Is it overdue?")).isEqualTo(SupportRouter.Lookup.DELAY);
    }

    @Test
    void classifiesOnlySupportedSignals() {
        var classifier = new DelayClassifier(Duration.ofMinutes(30), Duration.ofMinutes(5),
                Duration.ofMinutes(1), Duration.ofMinutes(45));
        Instant now = Instant.now();
        TrackingView order = mock(TrackingView.class);
        when(order.getUpdatedAt()).thenReturn(now.minusSeconds(3600));
        when(order.getStatus()).thenReturn(OrderStatus.PLACED);
        assertThat(classifier.classify(order, null, now)).isEqualTo(INSUFFICIENT_DATA);
        when(order.getStatus()).thenReturn(OrderStatus.ACCEPTED);
        assertThat(classifier.classify(order, null, now)).isEqualTo(RESTAURANT_PREPARATION_DELAY);
        when(order.getStatus()).thenReturn(OrderStatus.READY);
        assertThat(classifier.classify(order, DispatchJob.Status.PENDING, now)).isEqualTo(RIDER_ASSIGNMENT_DELAY);
        when(order.getRiderId()).thenReturn(UUID.randomUUID());
        assertThat(classifier.classify(order, null, now)).isEqualTo(INSUFFICIENT_DATA);
        when(order.getLocationTime()).thenReturn(now.minusSeconds(60));
        assertThat(classifier.classify(order, null, now)).isEqualTo(RIDER_LOCATION_STALE);
        when(order.getLocationTime()).thenReturn(now);
        assertThat(classifier.classify(order, null, now)).isEqualTo(NO_DELAY);
        when(order.getStatus()).thenReturn(OrderStatus.PICKED_UP);
        assertThat(classifier.classify(order, null, now)).isEqualTo(DELIVERY_DELAY);
    }
}
