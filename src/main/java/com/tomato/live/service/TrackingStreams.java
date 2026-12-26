package com.tomato.live.service;

import com.tomato.live.dto.TrackingResponse;
import com.tomato.live.entity.UserRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Component
public class TrackingStreams {
    private static final Logger log = LoggerFactory.getLogger(TrackingStreams.class);
    private final TrackingService tracking;
    private final Set<Client> clients = ConcurrentHashMap.newKeySet();
    private final Set<UUID> queued = ConcurrentHashMap.newKeySet();
    private final ExecutorService writer = Executors.newSingleThreadExecutor(Thread.ofPlatform()
            .name("tracking-writer").daemon().factory());

    public TrackingStreams(TrackingService tracking) {
        this.tracking = tracking;
    }

    public SseEmitter subscribe(UUID orderId, UUID actorId, UserRole role, Instant expiresAt) {
        tracking.authorize(orderId, actorId, role);
        Client client = new Client(orderId, expiresAt);
        clients.add(client);
        // Register before reading the initial snapshot so a concurrent commit cannot be missed.
        refresh(orderId);
        return client.emitter;
    }

    @TransactionalEventListener
    public void orderChanged(TrackingService.OrderChanged event) {
        if (clients.stream().anyMatch(c -> c.orderId.equals(event.orderId()))) {
            refresh(event.orderId());
        }
    }

    @TransactionalEventListener
    public void locationChanged(TrackingService.LocationChanged event) {
        if (!clients.isEmpty()) {
            // Match on the writer so an assignment being sent cannot hide the next ping.
            writer.execute(() -> clients.stream().filter(c -> event.riderId().equals(c.riderId()))
                    .map(c -> c.orderId).distinct().forEach(this::refresh));
        }
    }

    private void refresh(UUID orderId) {
        if (!queued.add(orderId)) {
            return;
        }
        writer.execute(() -> {
            queued.remove(orderId);
            var viewers = clients.stream().filter(c -> c.orderId.equals(orderId)).toList();
            if (viewers.isEmpty()) {
                return;
            }
            try {
                TrackingResponse snapshot = tracking.snapshot(orderId);
                for (Client client : viewers) {
                    if (!snapshot.equals(client.last)) {
                        client.send(SseEmitter.event().name("tracking").data(snapshot));
                        client.last = snapshot;
                    }
                    if (snapshot.finished()) {
                        client.close();
                    }
                }
            } catch (RuntimeException ex) {
                log.warn("Could not refresh tracking for order {}", orderId, ex);
                viewers.forEach(Client::close);
            }
        });
    }

    @Scheduled(fixedDelay = 15000)
    public void heartbeat() {
        if (!clients.isEmpty()) {
            writer.execute(() -> clients.stream().filter(c -> c.last != null)
                    .forEach(c -> c.send(SseEmitter.event().comment("heartbeat"))));
        }
    }

    @EventListener(ContextClosedEvent.class)
    public void shutdown() {
        writer.shutdownNow();
        clients.forEach(Client::close);
    }

    private final class Client {
        private final UUID orderId;
        private final Instant expiresAt;
        private final SseEmitter emitter;
        private TrackingResponse last;

        Client(UUID orderId, Instant expiresAt) {
            this.orderId = orderId;
            this.expiresAt = expiresAt;
            long timeout = Duration.between(Instant.now(), expiresAt).toMillis();
            emitter = new SseEmitter(Math.max(1, timeout));
            emitter.onCompletion(() -> clients.remove(this));
            emitter.onTimeout(this::close);
            emitter.onError(error -> clients.remove(this));
        }

        UUID riderId() {
            return last == null || last.rider() == null ? null : last.rider().id();
        }

        void send(SseEmitter.SseEventBuilder event) {
            if (!clients.contains(this) || !Instant.now().isBefore(expiresAt)) {
                close();
                return;
            }
            try {
                emitter.send(event);
            } catch (IOException | RuntimeException ex) {
                clients.remove(this);
            }
        }

        void close() {
            if (clients.remove(this)) {
                emitter.complete();
            }
        }
    }
}
