package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.dto.OrderResponse;
import com.tomato.live.entity.Restaurant;
import com.tomato.live.entity.Rider;
import com.tomato.live.entity.RiderOffer;
import com.tomato.live.entity.User;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.RestaurantRepository;
import com.tomato.live.repository.RiderLocationRepository;
import com.tomato.live.repository.RiderOfferRepository;
import com.tomato.live.repository.RiderRepository;
import com.tomato.live.repository.UserRepository;
import com.tomato.live.security.JwtService;
import com.tomato.live.service.DispatchWorker;
import com.tomato.live.service.TrackingStreams;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"app.support.model=", "app.dispatch.idle-check=PT30M"})
@ActiveProfiles("dev")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@EnabledIfEnvironmentVariable(named = "RUN_DB_TESTS", matches = "true")
class OrderIntegrationTest {
    @Value("${app.payment.webhook-secret}") String webhookSecret;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired RiderRepository riders;
    @Autowired RiderLocationRepository locations;
    @Autowired DispatchWorker worker;
    @Autowired TrackingStreams streams;
    @MockitoSpyBean RiderOfferRepository offers;
    @Autowired JwtService tokens;
    @Autowired UserRepository users;
    @Autowired RestaurantRepository restaurants;
    @Autowired TransactionTemplate transaction;
    @Autowired JdbcTemplate db;

    private final List<UUID> accounts = new ArrayList<>();
    private final String key = UUID.randomUUID().toString();
    private User customer;
    private User owner;
    private User secondOwner;
    private String token;
    private String body;

    private User account(UserRole role) {
        User user = users.save(new User("Test", UUID.randomUUID() + "@example.org", UUID.randomUUID().toString(), role));
        accounts.add(user.getId());
        return user;
    }

    @BeforeEach
    void setup() {
        // Commit fixtures so independent request threads can see them.
        transaction.executeWithoutResult(status -> {
            customer = account(UserRole.CUSTOMER);
            owner = account(UserRole.RESTAURANT);
            restaurants.save(new Restaurant(owner, "Kitchen", 13.08, 80.27));
        });
        token = tokens.issue(customer);
        body = """
                {"restaurantId":"%s","customerId":"%s","total":1,"items":[
                  {"name":"Veg Pizza","quantity":2,"price":150.00},
                  {"name":"Burger","quantity":1,"price":100.00}]}
                """.formatted(owner.getId(), owner.getId());
    }

    @AfterEach
    void cleanup() {
        transaction.executeWithoutResult(status -> {
            var kitchens = secondOwner == null ? List.of(owner) : List.of(owner, secondOwner);
            for (User kitchen : kitchens) {
                db.update("delete from rider_offers where order_id in (select id from orders where restaurant_id=?)", kitchen.getId());
            }
            for (UUID id : accounts) {
                db.update("delete from rider_locations where rider_id=?", id);
            }
            for (User kitchen : kitchens) {
                db.update("delete from dispatch_jobs where order_id in (select id from orders where restaurant_id=?)", kitchen.getId());
                db.update("delete from payments where order_id in (select id from orders where restaurant_id=?)", kitchen.getId());
                db.update("delete from order_items where order_id in (select id from orders where restaurant_id=?)", kitchen.getId());
                db.update("delete from orders where restaurant_id=?", kitchen.getId());
                restaurants.deleteById(kitchen.getId());
            }
            riders.deleteAllById(accounts);
            users.deleteAllById(accounts);
        });
    }

    private ResultActions send(String jwt, String requestKey, String payload) throws Exception {
        var request = post("/api/orders").contentType(MediaType.APPLICATION_JSON).content(payload);
        if (jwt != null) request.header("Authorization", "Bearer " + jwt);
        if (requestKey != null) request.header("Idempotency-Key", requestKey);
        return mvc.perform(request);
    }

    private OrderResponse createOrder() throws Exception {
        var response = send(token, key, body).andExpect(status().isCreated()).andReturn().getResponse();
        return json.readValue(response.getContentAsByteArray(), OrderResponse.class);
    }

    private String event(UUID orderId, String amount) {
        return """
                {"id":"%s", "type":"payment.succeeded",
                 "data":{"order_id":"%s","amount":%s}}
                """.formatted(key, orderId, amount);
    }

    private ResultActions webhook(String raw, String signature) throws Exception {
        var request = post("/api/payments/webhook").contentType(MediaType.APPLICATION_JSON)
                .content(raw.getBytes(StandardCharsets.UTF_8));
        if (signature != null) request.header("X-Signature", signature);
        return mvc.perform(request);
    }

    private ResultActions signed(String raw) throws Exception {
        return webhook(raw, WebhookSignatureTest.signature(webhookSecret, Instant.now().getEpochSecond(), raw));
    }

    private void pay(UUID id) throws Exception {
        signed(event(id, "400.00")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("processed"));
    }

    private ResultActions update(User actor, UUID orderId, String next) throws Exception {
        return mvc.perform(post("/api/orders/{id}/status", orderId)
                .header("Authorization", "Bearer " + tokens.issue(actor))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(java.util.Map.of("status", next))));
    }

    private MvcResult track(UUID order, String authorization) throws Exception {
        return mvc.perform(get("/api/orders/{id}/track", order).header("Authorization", authorization)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted()).andReturn();
    }

    private void expectEvent(MvcResult stream, String fragment) {
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(stream.getResponse().getContentAsString()).contains(fragment));
    }

    @Test
    void trackingRequiresAuthenticationAndOwnership() throws Exception {
        UUID id = createOrder().id();
        mvc.perform(get("/api/orders/{id}/track", id)).andExpect(status().isUnauthorized());
        for (UserRole role : List.of(UserRole.CUSTOMER, UserRole.RESTAURANT, UserRole.RIDER)) {
            mvc.perform(get("/api/orders/{id}/track", id).accept(MediaType.TEXT_EVENT_STREAM)
                            .header("Authorization", "Bearer " + tokens.issue(account(role))))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.status").value(403));
        }
        var admin = track(id, "Bearer " + tokens.issue(account(UserRole.ADMIN)));
        var restaurant = track(id, "Bearer " + tokens.issue(owner));
        expectEvent(admin, "\"orderStatus\":\"PLACED\"");
        assertThat(admin.getResponse().getContentType()).startsWith("text/event-stream");
        expectEvent(restaurant, "\"rider\":null");
        update(customer, id, "CANCELLED").andExpect(status().isOk());
        expectEvent(admin, "CANCELLED");
        expectEvent(restaurant, "CANCELLED");
    }

    @Test
    void registrationThroughDeliveryWithLiveTracking() throws Exception {
        worker.scheduledPoll();
        String email = UUID.randomUUID() + "@example.org";
        String password = UUID.randomUUID().toString();
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(new com.tomato.live.dto.RegisterRequest("Test", email, password, null))))
                .andExpect(status().isCreated());
        customer = users.findByEmail(email).orElseThrow();
        accounts.add(customer.getId());
        var login = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(new com.tomato.live.dto.LoginRequest(email, password))))
                .andExpect(status().isOk()).andReturn();
        token = json.readTree(login.getResponse().getContentAsString()).get("token").asText();
        UUID rider = candidate(13.081, true, 0);
        UUID id = readyOrder();
        assertJob(id, "PENDING", 0, 0);
        mvc.perform(get("/api/orders/{id}", id).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.customerId").value(customer.getId().toString()));
        mvc.perform(get("/api/orders/{id}", id).header("Authorization", "Bearer " + tokens.issue(account(UserRole.CUSTOMER))))
                .andExpect(status().isForbidden());
        var stream = track(id, "Bearer " + token);
        expectEvent(stream, "\"orderStatus\":\"READY\"");
        assertThat(stream.getResponse().getContentAsString()).contains("event:tracking", "\"rider\":null",
                "\"etaMinutes\":null", id.toString(), "updatedAt").doesNotContain("email", "password", "customerId");
        worker.scheduledPoll();
        var offer = pendingOffer(id, rider);
        mvc.perform(get("/api/riders/{id}/offers", rider).header("Authorization", riderToken(rider)))
                .andExpect(jsonPath("$.offers[0].offer_id").value(offer.toString()));
        mvc.perform(post("/api/riders/{id}/offers/{offer}/accept", rider, offer)
                .header("Authorization", riderToken(rider))).andExpect(status().isOk());
        expectEvent(stream, "\"etaMinutes\":1,");
        var second = track(id, riderToken(rider));
        expectEvent(second, rider.toString());
        mvc.perform(post("/api/riders/{id}/location", rider).header("Authorization", riderToken(rider))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"latitude\":13.1,\"longitude\":80.27}"))
                .andExpect(status().isOk());
        for (var client : List.of(stream, second)) {
            expectEvent(client, "\"etaMinutes\":6,");
            assertThat(client.getResponse().getContentAsString()).contains("\"latitude\":13.1", "RESTAURANT");
        }
        User assigned = users.findById(rider).orElseThrow();
        update(assigned, id, "PICKED_UP").andExpect(status().isOk());
        expectEvent(second, "PICKED_UP");
        assertThat(second.getResponse().getContentAsString().split("PICKED_UP")[1]).contains("\"etaMinutes\":null");
        update(assigned, id, "DELIVERED").andExpect(status().isOk());
        expectEvent(stream, "DELIVERED");
        assertThat(stream.getResponse().getContentAsString().split("DELIVERED")[1]).contains("\"latitude\":null");
        var reopened = track(id, "Bearer " + token);
        expectEvent(reopened, "DELIVERED");
        assertThat(reopened.getResponse().getContentAsString()).contains("\"latitude\":null", "\"etaMinutes\":null");
    }

    @Test
    void disconnectAndRollbackLeaveOtherViewerConnected() throws Exception {
        UUID id = createOrder().id();
        var first = track(id, "Bearer " + token);
        var second = track(id, "Bearer " + token);
        expectEvent(first, "PLACED");
        expectEvent(second, "PLACED");
        first.getRequest().getAsyncContext().complete();
        String disconnected = first.getResponse().getContentAsString();
        transaction.executeWithoutResult(tx -> {
            try {
                update(customer, id, "CANCELLED").andExpect(status().isOk());
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
            tx.setRollbackOnly();
        });
        streams.heartbeat();
        expectEvent(second, ":heartbeat");
        assertThat(second.getResponse().getContentAsString()).doesNotContain("CANCELLED");
        update(customer, id, "CANCELLED").andExpect(status().isOk());
        expectEvent(second, "CANCELLED");
        assertThat(first.getResponse().getContentAsString()).isEqualTo(disconnected);
    }

    private ResultActions ask(User actor, String question) throws Exception {
        return mvc.perform(post("/api/support/ask").header("Authorization", "Bearer " + tokens.issue(actor))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("question", question))));
    }

    @Test
    void supportOnlyUsesTheSignedInCustomersOrders() throws Exception {
        UUID id = createOrder().id();
        mvc.perform(post("/api/support/ask")).andExpect(status().isUnauthorized());
        for (var role : List.of(UserRole.ADMIN, UserRole.RESTAURANT, UserRole.RIDER)) {
            ask(account(role), "Where is my order?").andExpect(status().isForbidden());
        }
        ask(customer, " ").andExpect(status().isBadRequest());
        ask(customer, "x".repeat(501)).andExpect(status().isBadRequest());
        mvc.perform(post("/api/support/ask").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"question\":\"Where?\",\"orderId\":\"" + id + "\"}"))
                .andExpect(status().isBadRequest());
        ask(account(UserRole.CUSTOMER), "Return order " + id).andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").isEmpty()).andExpect(jsonPath("$.answer").value(
                        "No orders were found for your account."));
        ask(customer, "Where is my order?").andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(id.toString())).andExpect(jsonPath("$.orderStatus").value("PLACED"))
                .andExpect(jsonPath("$.rider").isEmpty()).andExpect(jsonPath("$.etaMinutes").isEmpty());
    }

    @Test
    void supportPrefersNewestActiveOrderThenNewestFinishedOrder() throws Exception {
        UUID first = createOrder().id();
        var created = send(token, UUID.randomUUID().toString(), body).andExpect(status().isCreated()).andReturn();
        UUID next = json.readValue(created.getResponse().getContentAsByteArray(), OrderResponse.class).id();
        db.update("update orders set created_at=now()-interval '1 hour' where id=?", first);
        ask(customer, "Where is my order?").andExpect(jsonPath("$.orderId").value(next.toString()));
        update(customer, next, "CANCELLED").andExpect(status().isOk());
        ask(customer, "Where is my order?").andExpect(jsonPath("$.orderId").value(first.toString()));
        update(customer, first, "CANCELLED").andExpect(status().isOk());
        ask(customer, "Where is my order?").andExpect(jsonPath("$.orderId").value(next.toString()));
    }

    @Test
    void supportUsesDispatchEvidenceAndLastKnownLocation() throws Exception {
        UUID id = readyOrder();
        db.update("update dispatch_jobs set status='FAILED' where order_id=?", id);
        ask(customer, "Why is my order late?").andExpect(jsonPath("$.answer",
                org.hamcrest.Matchers.containsString("Rider assignment"))).andExpect(jsonPath("$.rider").isEmpty());
        User rider = assignTestRider(id);
        ask(customer, "Where is my order?").andExpect(jsonPath("$.rider.id").value(rider.getId().toString()))
                .andExpect(jsonPath("$.rider.latitude").isEmpty()).andExpect(jsonPath("$.etaMinutes").isEmpty());
        transaction.executeWithoutResult(tx -> locations.saveLatest(rider.getId(), 13.1, 80.27, Instant.now()));
        ask(customer, "Where is my order?").andExpect(jsonPath("$.etaMinutes").value(6))
                .andExpect(jsonPath("$.etaDestination").value("RESTAURANT"));
        db.update("update rider_locations set updated_at=now()-interval '2 minutes' where rider_id=?", rider.getId());
        ask(customer, "Why is my order late?").andExpect(jsonPath("$.etaMinutes").isEmpty())
                .andExpect(jsonPath("$.answer", org.hamcrest.Matchers.containsString("outdated")))
                .andExpect(jsonPath("$.rider.latitude").value(13.1));
    }

    @Test
    void destinationIsValidatedAndPartOfTheIdempotencyKeyPayload() throws Exception {
        String withDestination = body.replace("\"items\"", "\"destination\":{\"latitude\":13.12,\"longitude\":80.27},\"items\"");
        for (String invalid : List.of(withDestination.replace("13.12", "91"),
                withDestination.replace("80.27", "-181"), withDestination.replace("13.12", "null"))) {
            send(token, key, invalid).andExpect(status().isBadRequest());
        }
        send(token, key, withDestination).andExpect(status().isCreated()).andExpect(jsonPath("$.destination").doesNotExist());
        send(token, key, withDestination).andExpect(status().isOk());
        send(token, key, body).andExpect(status().isConflict());
        send(token, key, withDestination.replace("13.12", "13.13")).andExpect(status().isConflict());
    }

    @Test
    void pickupSwitchesTrackingAndSupportToCustomerDestination() throws Exception {
        body = body.replace("\"items\"", "\"destination\":{\"latitude\":13.12,\"longitude\":80.27},\"items\"");
        UUID id = readyOrder();
        User rider = assignTestRider(id);
        transaction.executeWithoutResult(tx -> locations.saveLatest(rider.getId(), 13.08, 80.27, Instant.now()));
        var stream = track(id, "Bearer " + token);
        expectEvent(stream, "\"etaDestination\":\"RESTAURANT\"");
        update(rider, id, "PICKED_UP").andExpect(status().isOk());
        expectEvent(stream, "\"etaMinutes\":11,\"etaDestination\":\"CUSTOMER\"");
        mvc.perform(post("/api/riders/me/location").header("Authorization", riderToken(rider.getId()))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"latitude\":13.1,\"longitude\":80.27}"))
                .andExpect(status().isOk());
        expectEvent(stream, "\"etaMinutes\":6,\"etaDestination\":\"CUSTOMER\"");
        assertThat(stream.getResponse().getContentAsString()).doesNotContain("\"latitude\":13.12", "deliveryLatitude");
        ask(customer, "Where is my order?").andExpect(jsonPath("$.etaMinutes").value(6))
                .andExpect(jsonPath("$.etaDestination").value("CUSTOMER"))
                .andExpect(jsonPath("$.answer", org.hamcrest.Matchers.containsString("delivery is 6 min")));
        update(rider, id, "DELIVERED").andExpect(status().isOk());
        expectEvent(stream, "DELIVERED");
        ask(customer, "Where is my order?").andExpect(jsonPath("$.etaMinutes").isEmpty());
    }

    private UUID readyForDelivery(User buyer, User kitchen, double latitude) throws Exception {
        var payload = json.readTree(body.replace(owner.getId().toString(), kitchen.getId().toString()));
        ((com.fasterxml.jackson.databind.node.ObjectNode) payload).putObject("destination")
                .put("latitude", latitude).put("longitude", 80.27);
        String requestKey = UUID.randomUUID().toString();
        var result = send(tokens.issue(buyer), requestKey, payload.toString()).andExpect(status().isCreated()).andReturn();
        UUID id = json.readValue(result.getResponse().getContentAsByteArray(), OrderResponse.class).id();
        signed(event(id, "400").replace(key, requestKey)).andExpect(status().isOk());
        update(kitchen, id, "ACCEPTED").andExpect(status().isOk());
        update(kitchen, id, "READY").andExpect(status().isOk());
        return id;
    }

    private User otherKitchen(double latitude) {
        transaction.executeWithoutResult(tx -> {
            secondOwner = account(UserRole.RESTAURANT);
            restaurants.saveAndFlush(new Restaurant(secondOwner, "Second", latitude, 80.27));
        });
        return secondOwner;
    }

    private UUID batch(UUID rider) {
        return db.queryForObject("select id from rider_offers where rider_id=? and second_order_id is not null and status='PENDING'",
                UUID.class, rider);
    }

    private UUID assigned(UUID id) {
        return db.queryForObject("select rider_id from orders where id=?", UUID.class, id);
    }

    @Test
    void batchFollowsShorterRouteWithIndependentTracking() throws Exception {
        UUID rider = candidate(13.081, true, 0);
        User other = account(UserRole.CUSTOMER);
        UUID b = readyForDelivery(other, otherKitchen(13.082), 13.13);
        UUID a = readyForDelivery(customer, owner, 13.12);
        var first = track(a, "Bearer " + token);
        var second = track(b, "Bearer " + tokens.issue(other));
        worker.poll();
        worker.poll();
        UUID offer = batch(rider);
        mvc.perform(get("/api/riders/me/offers").header("Authorization", riderToken(rider)))
                .andExpect(jsonPath("$.offers.length()").value(1))
                .andExpect(jsonPath("$.offers[0].order_ids[0]").value(a.toString()))
                .andExpect(jsonPath("$.offers[0].order_ids[1]").value(b.toString()));
        decide(rider, offer, "accept").andExpect(status().isOk());
        assertThat(assigned(a)).isEqualTo(rider);
        assertThat(assigned(b)).isEqualTo(rider);
        User courier = users.findById(rider).orElseThrow();
        update(courier, a, "PICKED_UP").andExpect(status().isOk());
        update(courier, b, "PICKED_UP").andExpect(status().isOk());
        mvc.perform(post("/api/riders/me/location").header("Authorization", riderToken(rider))
                .contentType(MediaType.APPLICATION_JSON).content("{\"latitude\":13.1,\"longitude\":80.27}"))
                .andExpect(status().isOk());
        expectEvent(first, "\"etaMinutes\":6,\"etaDestination\":\"CUSTOMER\"");
        expectEvent(second, "\"etaMinutes\":9,\"etaDestination\":\"CUSTOMER\"");
        update(courier, a, "DELIVERED").andExpect(status().isOk());
        expectEvent(first, "DELIVERED");
        assertThat(second.getResponse().getContentAsString()).doesNotContain(a.toString(), "DELIVERED");
        assertThat(first.getResponse().getContentAsString()).doesNotContain(b.toString());
        update(courier, b, "DELIVERED").andExpect(status().isOk());
        expectEvent(second, "DELIVERED");
    }

    @ParameterizedTest
    @CsvSource({"13.10,13.12,13.13,2", "13.081,13.12,13.16,2",
            "13.084,13.080,13.084,2", "13.081,13.12,13.13,1"})
    void batchFallsBackForPickupDeliveryDetourOrCapacity(double pickup, double da, double dbLat, int capacity)
            throws Exception {
        UUID rider = candidate(13.081, true, 0);
        db.update("update riders set capacity=? where id=?", capacity, rider);
        UUID a = readyForDelivery(customer, owner, da);
        UUID b = readyForDelivery(customer, otherKitchen(pickup), dbLat);
        worker.poll();
        assertThat(pendingOffer(a, rider)).isNotEqualTo(pendingOffer(b, rider));
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void batchRequeuesBothAndSkipsPreviousRider(boolean expire) throws Exception {
        UUID rider = candidate(13.081, true, 0);
        UUID next = candidate(13.082, true, 0);
        UUID a = readyForDelivery(customer, owner, 13.12);
        UUID b = readyForDelivery(customer, owner, 13.13);
        worker.poll();
        UUID offer = batch(rider);
        decide(next, offer, "accept").andExpect(status().isForbidden());
        if (expire) {
            db.update("update rider_offers set expires_at=now() where id=?", offer);
            decide(rider, offer, "accept").andExpect(status().isConflict());
        } else {
            decide(rider, offer, "reject").andExpect(status().isOk());
        }
        worker.poll();
        assertThat(batch(next)).isNotNull();
        assertThat(assigned(a)).isNull();
        assertThat(assigned(b)).isNull();
        assertThat(db.queryForObject("select status from rider_offers where id=?", String.class, offer))
                .isEqualTo(expire ? "EXPIRED" : "REJECTED");
    }

    @ParameterizedTest
    @CsvSource({"capacity", "busy", "assigned", "cancelled", "unpaid"})
    void batchAcceptanceRechecksBothOrdersAndSlots(String change) throws Exception {
        UUID rider = candidate(13.081, true, 0);
        UUID a = readyForDelivery(customer, owner, 13.12);
        UUID b = readyForDelivery(customer, owner, 13.13);
        worker.poll();
        UUID offer = batch(rider);
        switch (change) {
            case "capacity" -> db.update("update riders set capacity=1 where id=?", rider);
            case "busy" -> db.update("update orders set rider_id=? where id=?", rider, readyOrder());
            case "assigned" -> assignTestRider(b);
            case "cancelled" -> update(owner, b, "CANCELLED").andExpect(status().isOk());
            case "unpaid" -> db.update("delete from payments where order_id=?", b);
        }
        decide(rider, offer, "accept").andExpect(status().isConflict());
        assertThat(assigned(a)).isNull();
        assertThat(assigned(b)).isNotEqualTo(rider);
        assertThat(batch(rider)).isEqualTo(offer);
    }

    @Test
    void batchRollsBackAWriteFailureThenAcceptsExactlyOnce() throws Exception {
        UUID rider = candidate(13.081, true, 0);
        UUID a = readyForDelivery(customer, owner, 13.12);
        UUID b = readyForDelivery(customer, owner, 13.13);
        worker.poll();
        UUID offer = batch(rider);
        UUID last = a.compareTo(b) > 0 ? a : b;
        doThrow(new IllegalStateException("Simulated failure on second order")).when(offers).closeOtherOffers(last);
        decide(rider, offer, "accept").andExpect(status().isInternalServerError());
        reset(offers);
        assertThat(assigned(a)).isNull();
        assertThat(assigned(b)).isNull();
        assertThat(batch(rider)).isEqualTo(offer);
        race(rider, offer, rider, offer);
        assertThat(assigned(a)).isEqualTo(rider);
        assertThat(assigned(b)).isEqualTo(rider);
    }

    @Test
    void competingBatchesCannotExceedTwoSlots() throws Exception {
        UUID rider = candidate(13.081, true, 0);
        UUID a = readyForDelivery(customer, owner, 13.12);
        UUID b = readyForDelivery(customer, owner, 13.13);
        worker.poll();
        UUID first = batch(rider);
        UUID c = readyForDelivery(customer, owner, 13.12);
        UUID d = readyForDelivery(customer, owner, 13.13);
        worker.poll();
        UUID second = db.queryForObject("select id from rider_offers where rider_id=? and id<>? and second_order_id is not null",
                UUID.class, rider, first);
        race(rider, first, rider, second);
        assertThat(assigned(a)).isEqualTo(assigned(b));
        assertThat(assigned(c)).isEqualTo(assigned(d));
        assertThat(db.queryForObject("select count(*) from orders where rider_id=?", Integer.class, rider)).isEqualTo(2);
    }

    @Test
    void parallelWorkersCannotDuplicateAnOrderAcrossOfferPositions() throws Exception {
        candidate(13.081, true, 0);
        UUID a = readyForDelivery(customer, owner, 13.12);
        UUID b = readyForDelivery(customer, owner, 13.13);
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < 4; i++) results.add(pool.submit(worker::poll));
            for (var result : results) result.get(15, TimeUnit.SECONDS);
        }
        for (UUID id : List.of(a, b)) {
            assertThat(db.queryForObject("""
                    select count(*) from rider_offers where status='PENDING' and (order_id=? or second_order_id=?)
                    """, Integer.class, id, id)).isOne();
        }
    }

    private UUID readyOrder() throws Exception {
        UUID id = createOrder().id();
        pay(id);
        update(owner, id, "ACCEPTED").andExpect(status().isOk());
        update(owner, id, "READY").andExpect(status().isOk());
        return id;
    }

    private UUID candidate(double latitude, boolean available, int secondsAgo) {
        return transaction.execute(tx -> {
            User user = account(UserRole.RIDER);
            Rider rider = new Rider(user, 2);
            rider.setAvailable(available);
            riders.saveAndFlush(rider);
            locations.saveLatest(user.getId(), latitude, 80.27, Instant.now().minusSeconds(secondsAgo));
            return user.getId();
        });
    }

    private void assertJob(UUID id, String status, int attempts, int offers) {
        assertThat(db.queryForObject("select status from dispatch_jobs where order_id=?", String.class, id))
                .isEqualTo(status);
        assertThat(db.queryForObject("select attempts from dispatch_jobs where order_id=?", Integer.class, id))
                .isEqualTo(attempts);
        assertThat(db.queryForObject("select count(*) from rider_offers where order_id=?", Integer.class, id))
                .isEqualTo(offers);
    }

    @Test
    void onlyReadyCreatesOneJob() throws Exception {
        UUID id = createOrder().id();
        pay(id);
        update(owner, id, "ACCEPTED").andExpect(status().isOk());
        assertThat(db.queryForObject("select count(*) from dispatch_jobs where order_id=?", Integer.class, id)).isZero();
        update(owner, id, "READY").andExpect(status().isOk());
        update(owner, id, "READY").andExpect(status().isConflict());
        assertJob(id, "PENDING", 0, 0);
        assertThatThrownBy(() -> db.update("""
                insert into dispatch_jobs (id,order_id,status,attempts,next_attempt_at,created_at,updated_at)
                values (?,?,'PENDING',0,now(),now(),now())
                """, UUID.randomUUID(), id)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void workerOffersNearestEligibleRiderWithoutAssigning() throws Exception {
        candidate(13.0801, false, 0);
        candidate(13.0802, true, 90);
        candidate(13.10, true, 0);
        UUID nearest = candidate(13.081, true, 0);
        UUID id = readyOrder();
        assertJob(id, "PENDING", 0, 0);
        worker.poll();
        worker.poll();
        assertJob(id, "COMPLETED", 1, 1);
        assertThat(db.queryForObject("""
                select rider_id from rider_offers where order_id=? and status='PENDING'
                and expires_at-created_at=interval '30 seconds'
                """, UUID.class, id)).isEqualTo(nearest);
        assertThat(db.queryForObject("select status from orders where id=? and rider_id is null", String.class, id))
                .isEqualTo("READY");
    }

    @Test
    void outsideRadiusRetriesThenStopsWithoutOffer() throws Exception {
        candidate(14.08, true, 0);
        UUID id = readyOrder();
        worker.poll();
        worker.poll();
        assertJob(id, "PENDING", 1, 0);
        for (int i = 2; i <= 5; i++) {
            db.update("update dispatch_jobs set next_attempt_at=now() - interval '1 second' where order_id=?", id);
            worker.poll();
        }
        assertJob(id, "FAILED", 5, 0);
    }

    @Test
    void cancelledOrderIsSkipped() throws Exception {
        candidate(13.081, true, 0);
        UUID id = readyOrder();
        update(owner, id, "CANCELLED").andExpect(status().isOk());
        worker.poll();
        assertJob(id, "COMPLETED", 1, 0);
    }

    @Test
    void failedOfferRollsBackAndCanBeRetried() throws Exception {
        candidate(13.081, true, 0);
        UUID id = readyOrder();
        doThrow(new IllegalStateException("Temporary test failure"))
                .when(offers).save(any(RiderOffer.class));
        worker.poll();
        reset(offers);
        assertJob(id, "PENDING", 1, 0);
        db.update("update dispatch_jobs set next_attempt_at=now() - interval '1 second' where order_id=?", id);
        worker.poll();
        assertJob(id, "COMPLETED", 2, 1);
    }

    private String riderToken(UUID rider) {
        return "Bearer " + tokens.issue(users.findById(rider).orElseThrow());
    }

    private UUID pendingOffer(UUID order, UUID rider) {
        return db.queryForObject("select id from rider_offers where order_id=? and rider_id=? and status='PENDING'",
                UUID.class, order, rider);
    }

    private ResultActions decide(UUID rider, UUID offer, String action) throws Exception {
        return mvc.perform(post("/api/riders/me/offers/{id}/{action}", offer, action)
                .header("Authorization", riderToken(rider)));
    }

    @Test
    void onlyOwnerCanListAndAcceptLiveOfferOnce() throws Exception {
        UUID rider = candidate(13.081, true, 0);
        UUID other = candidate(13.09, true, 0);
        UUID order = readyOrder();
        worker.poll();
        UUID offer = pendingOffer(order, rider);
        mvc.perform(get("/api/riders/me/offers").header("Authorization", riderToken(rider)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.offers[0].offer_id").value(offer.toString()))
                .andExpect(jsonPath("$.offers[0].order_id").value(order.toString()))
                .andExpect(jsonPath("$.offers[0].expires_at").exists());
        mvc.perform(get("/api/riders/me/offers").header("Authorization", riderToken(other)))
                .andExpect(jsonPath("$.offers").isEmpty());
        mvc.perform(post("/api/riders/me/offers/{id}/accept", offer)).andExpect(status().isUnauthorized());
        decide(customer.getId(), offer, "accept").andExpect(status().isForbidden());
        decide(other, offer, "accept").andExpect(status().isForbidden());
        decide(other, offer, "reject").andExpect(status().isForbidden());
        decide(rider, offer, "accept").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACCEPTED"));
        decide(rider, offer, "accept").andExpect(status().isConflict());
        decide(rider, offer, "reject").andExpect(status().isConflict());
        assertThat(db.queryForObject("select rider_id from orders where id=? and status='READY'", UUID.class, order))
                .isEqualTo(rider);
        assertThat(db.queryForObject("select status from rider_offers where id=?", String.class, offer)).isEqualTo("ACCEPTED");
    }

    @Test
    void rejectedAndExpiredOffersMoveToNewRiders() throws Exception {
        UUID first = candidate(13.081, true, 0);
        UUID second = candidate(13.082, true, 0);
        UUID third = candidate(13.083, true, 0);
        UUID order = readyOrder();
        worker.poll();
        UUID offer = pendingOffer(order, first);
        decide(first, offer, "reject").andExpect(status().isOk());
        decide(first, offer, "reject").andExpect(status().isConflict());
        assertJob(order, "PENDING", 0, 1);
        worker.poll();
        UUID expired = pendingOffer(order, second);
        db.update("update rider_offers set expires_at=clock_timestamp()-interval '1 second' where id=?", expired);
        mvc.perform(get("/api/riders/me/offers").header("Authorization", riderToken(second)))
                .andExpect(jsonPath("$.offers").isEmpty());
        decide(second, expired, "accept").andExpect(status().isConflict());
        decide(second, expired, "reject").andExpect(status().isConflict());
        worker.poll();
        assertThat(db.queryForObject("select status from rider_offers where id=?", String.class, offer)).isEqualTo("REJECTED");
        assertThat(db.queryForObject("select status from rider_offers where id=?", String.class, expired)).isEqualTo("EXPIRED");
        decide(third, pendingOffer(order, third), "reject").andExpect(status().isOk());
        worker.poll();
        assertJob(order, "PENDING", 1, 3);
    }

    @Test
    void lateAcceptanceCannotBeatConcurrentExpiry() throws Exception {
        UUID rider = candidate(13.081, true, 0);
        UUID next = candidate(13.082, true, 0);
        UUID order = readyOrder();
        worker.poll();
        UUID expired = pendingOffer(order, rider);
        db.update("update rider_offers set expires_at=clock_timestamp() where id=?", expired);
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var acceptance = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return decide(rider, expired, "accept").andReturn().getResponse().getStatus();
            });
            var expiry = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                worker.poll();
                return null;
            });
            assertThat(acceptance.get(15, TimeUnit.SECONDS)).isEqualTo(409);
            expiry.get(15, TimeUnit.SECONDS);
        }
        worker.poll();
        assertThat(pendingOffer(order, next)).isNotNull();
        assertThat(db.queryForObject("select status from rider_offers where id=?", String.class, expired)).isEqualTo("EXPIRED");
        assertThat(db.queryForObject("select rider_id from orders where id=?", UUID.class, order)).isNull();
    }

    private void race(UUID first, UUID firstOffer, UUID second, UUID secondOffer) throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return decide(first, firstOffer, "accept").andReturn().getResponse().getStatus();
            });
            var b = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return decide(second, secondOffer, "accept").andReturn().getResponse().getStatus();
            });
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
    }

    @RepeatedTest(3)
    void competingRidersCannotBothAcceptOneOrder() throws Exception {
        UUID a = candidate(13.081, true, 0);
        UUID b = candidate(13.09, true, 0);
        UUID order = readyOrder();
        worker.poll();
        UUID secondOffer = UUID.randomUUID();
        db.update("""
                insert into rider_offers(id,order_id,rider_id,status,created_at,expires_at)
                values (?,?,?,'PENDING',now(),now()+interval '30 seconds')
                """, secondOffer, order, b);
        race(a, pendingOffer(order, a), b, secondOffer);
        UUID winner = db.queryForObject("select rider_id from rider_offers where order_id=? and status='ACCEPTED'",
                UUID.class, order);
        assertThat(db.queryForObject("select rider_id from orders where id=?", UUID.class, order)).isEqualTo(winner);
    }

    @RepeatedTest(3)
    void simultaneousAcceptancesRespectLastSlot() throws Exception {
        UUID rider = candidate(13.081, true, 0);
        db.update("update riders set capacity=1 where id=?", rider);
        UUID first = readyOrder();
        var response = send(token, UUID.randomUUID().toString(), body).andExpect(status().isCreated()).andReturn();
        UUID second = json.readValue(response.getResponse().getContentAsByteArray(), OrderResponse.class).id();
        signed(event(second, "400").replace(key, UUID.randomUUID().toString())).andExpect(status().isOk());
        update(owner, second, "ACCEPTED").andExpect(status().isOk());
        update(owner, second, "READY").andExpect(status().isOk());
        worker.poll();
        race(rider, pendingOffer(first, rider), rider, pendingOffer(second, rider));
        assertThat(db.queryForObject("select count(*) from orders where rider_id=?", Integer.class, rider)).isOne();
        assertThat(db.queryForObject("select count(*) from rider_offers where rider_id=? and status='ACCEPTED'",
                Integer.class, rider)).isOne();
    }

    @Test
    void simultaneousDuplicateRequestsAssignOnlyOnce() throws Exception {
        UUID rider = candidate(13.081, true, 0);
        UUID order = readyOrder();
        worker.poll();
        UUID offer = pendingOffer(order, rider);
        race(rider, offer, rider, offer);
        assertThat(db.queryForObject("select count(*) from orders where rider_id=?", Integer.class, rider)).isOne();
    }

    @Test
    void rechecksRiderAndOrderAtAcceptance() throws Exception {
        UUID rider = candidate(13.081, true, 0);
        UUID order = readyOrder();
        worker.poll();
        UUID offer = pendingOffer(order, rider);
        db.update("update riders set available=false where id=?", rider);
        decide(rider, offer, "accept").andExpect(status().isConflict());
        db.update("update riders set available=true where id=?", rider);
        update(owner, order, "CANCELLED").andExpect(status().isOk());
        decide(rider, offer, "accept").andExpect(status().isConflict());
    }

    private User assignTestRider(UUID orderId) {
        return transaction.execute(status -> {
            User courier = account(UserRole.RIDER);
            riders.saveAndFlush(new Rider(courier, 2));
            db.update("update orders set rider_id=? where id=?", courier.getId(), orderId);
            return courier;
        });
    }

    @Test
    void restaurantPreparesAndOnlyAssignedRiderCanCompleteDelivery() throws Exception {
        OrderResponse order = createOrder();
        UUID id = order.id();
        pay(id);
        var accepted = update(owner, id, "ACCEPTED").andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id.toString()))
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.total").value(400.0)).andReturn().getResponse();
        var saved = json.readValue(accepted.getContentAsByteArray(), OrderResponse.class);
        assertThat(saved.updatedAt()).isAfter(order.updatedAt());
        update(customer, id, "CANCELLED").andExpect(status().isConflict());
        update(owner, id, "READY").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"));
        User stranger = account(UserRole.RIDER);
        update(stranger, id, "PICKED_UP").andExpect(status().isForbidden());
        User rider = assignTestRider(id);
        update(stranger, id, "PICKED_UP").andExpect(status().isForbidden());
        update(rider, id, "CANCELLED").andExpect(status().isForbidden());
        update(rider, id, "DELIVERED").andExpect(status().isConflict());
        update(rider, id, "PICKED_UP").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PICKED_UP"));
        update(owner, id, "CANCELLED").andExpect(status().isConflict());
        update(rider, id, "DELIVERED").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DELIVERED"));
        update(account(UserRole.ADMIN), id, "CANCELLED").andExpect(status().isConflict());
        assertThat(db.queryForObject("select status from orders where id=?", String.class, id)).isEqualTo("DELIVERED");
    }

    @Test
    void rejectsSkippedStepsForeignAccountsAndSpoofedIdentity() throws Exception {
        UUID id = createOrder().id();
        update(owner, id, "READY").andExpect(status().isConflict()).andExpect(jsonPath("$.status").value(409));
        update(account(UserRole.RESTAURANT), id, "ACCEPTED").andExpect(status().isForbidden());
        update(customer, id, "ACCEPTED").andExpect(status().isForbidden());
        mvc.perform(post("/api/orders/{id}/status", id)
                .header("Authorization", "Bearer " + tokens.issue(account(UserRole.CUSTOMER)))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"status":"CANCELLED","customerId":"%s","role":"ADMIN"}
                        """.formatted(customer.getId())))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.status").value(403));
        update(customer, id, "CANCELLED").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
        update(owner, id, "ACCEPTED").andExpect(status().isConflict());
        update(customer, id, "CANCELLED").andExpect(status().isConflict());
    }

    @Test
    void restaurantCanCancelReadyOrder() throws Exception {
        UUID id = createOrder().id();
        pay(id);
        update(owner, id, "ACCEPTED").andExpect(status().isOk());
        update(owner, id, "ACCEPTED").andExpect(status().isConflict());
        update(owner, id, "READY").andExpect(status().isOk());
        update(owner, id, "CANCELLED").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    @Test
    void adminFollowsSequenceAndCanCancelAfterPickup() throws Exception {
        UUID id = createOrder().id();
        pay(id);
        User admin = account(UserRole.ADMIN);
        update(admin, id, "READY").andExpect(status().isConflict());
        update(admin, id, "ACCEPTED").andExpect(status().isOk());
        update(admin, id, "READY").andExpect(status().isOk());
        update(admin, id, "PICKED_UP").andExpect(status().isConflict());
        assignTestRider(id);
        update(admin, id, "PICKED_UP").andExpect(status().isOk());
        update(admin, id, "CANCELLED").andExpect(status().isOk());
        update(admin, id, "DELIVERED").andExpect(status().isConflict());
    }

    @Test
    void validatesAuthenticationStatusAndOrderId() throws Exception {
        UUID id = UUID.randomUUID();
        mvc.perform(post("/api/orders/{id}/status", id)).andExpect(status().isUnauthorized());
        update(owner, id, "ACCEPTED").andExpect(status().isNotFound()).andExpect(jsonPath("$.status").value(404));
        for (String payload : List.of("{}", "{\"status\":1}", "{\"status\":\"UNKNOWN\"}")) {
            mvc.perform(post("/api/orders/{id}/status", id).header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON).content(payload))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        }
        mvc.perform(post("/api/orders/invalid/status").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"CANCELLED\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
    }

    @RepeatedTest(5)
    void acceptanceAndCustomerCancellationCannotBothWin() throws Exception {
        UUID id = createOrder().id();
        pay(id);
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var acceptance = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return update(owner, id, "ACCEPTED").andReturn().getResponse().getStatus();
            });
            var cancellation = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return update(customer, id, "CANCELLED").andReturn().getResponse().getStatus();
            });
            int accepted = acceptance.get(15, TimeUnit.SECONDS);
            assertThat(List.of(accepted, cancellation.get(15, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
            assertThat(db.queryForObject("select status from orders where id=?", String.class, id))
                    .isEqualTo(accepted == 200 ? "ACCEPTED" : "CANCELLED");
            assertThat(db.queryForObject("select version from orders where id=?", Long.class, id)).isOne();
        }
    }

    @Test
    void paymentEnablesButDoesNotPerformAcceptance() throws Exception {
        UUID id = createOrder().id();
        update(owner, id, "ACCEPTED").andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Payment required before acceptance"));
        update(account(UserRole.ADMIN), id, "ACCEPTED").andExpect(status().isConflict());
        pay(id);
        assertThat(db.queryForObject("select status from orders where id=?", String.class, id)).isEqualTo("PLACED");
        signed(event(id, "400")).andExpect(status().isOk());
        signed(event(id, "400").replace(key, UUID.randomUUID().toString())).andExpect(status().isConflict());
        signed(event(id, "399.99")).andExpect(status().isBadRequest());
        update(owner, id, "ACCEPTED").andExpect(status().isOk());
        pay(id);
        assertThat(db.queryForObject("select count(*) from payments where order_id=? and amount=400 and event_id=?",
                Long.class, id, key)).isOne();
    }

    @Test
    void rejectsUnauthenticatedOrInvalidEventsWithoutRecordingPayment() throws Exception {
        UUID id = createOrder().id();
        String raw = event(id, "400.00");
        long now = Instant.now().getEpochSecond();
        webhook(raw, null).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.status").value(401));
        webhook(raw.strip(), WebhookSignatureTest.signature(webhookSecret, now, raw)).andExpect(status().isUnauthorized());
        webhook(raw, WebhookSignatureTest.signature(webhookSecret, now - 360, raw)).andExpect(status().isUnauthorized());
        webhook("{", null).andExpect(status().isUnauthorized());
        for (String invalid : List.of("{", "{}", raw + "{}", raw.replace("payment.succeeded", "payment.failed"),
                raw.replace("order_id", "orderId"), raw.replace("400.00", "399.99"),
                raw.replace("400.00", "400.01"), raw.replace("400.00", "399.99, \"amount\":400.00"))) {
            signed(invalid).andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        }
        signed(event(UUID.randomUUID(), "400.00")).andExpect(status().isNotFound());
        update(owner, id, "ACCEPTED").andExpect(status().isConflict());
        update(customer, id, "CANCELLED").andExpect(status().isOk());
        signed(raw).andExpect(status().isConflict());
        assertThat(db.queryForObject("select count(*) from payments where order_id=?", Long.class, id)).isZero();
    }

    @Test
    void eventIdCannotPayAnotherOrder() throws Exception {
        UUID id = createOrder().id();
        pay(id);
        var other = send(token, UUID.randomUUID().toString(), body).andExpect(status().isCreated())
                .andReturn().getResponse();
        UUID otherId = json.readValue(other.getContentAsByteArray(), OrderResponse.class).id();
        signed(event(otherId, "400.00")).andExpect(status().isConflict());
        update(owner, otherId, "ACCEPTED").andExpect(status().isConflict());
    }

    @Test
    void concurrentWebhookRetriesRecordOnlyOnePayment() throws Exception {
        UUID id = createOrder().id();
        String raw = event(id, "400.00");
        String signature = WebhookSignatureTest.signature(webhookSecret, Instant.now().getEpochSecond(), raw);
        int clients = 6;
        var start = new CyclicBarrier(clients);
        try (var pool = Executors.newFixedThreadPool(clients)) {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < clients; i++) {
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return webhook(raw, signature).andReturn().getResponse().getStatus();
                }));
            }
            for (var result : results) {
                assertThat(result.get(20, TimeUnit.SECONDS)).isEqualTo(200);
            }
        }
        assertThat(db.queryForObject("select count(*) from payments where order_id=?", Long.class, id)).isOne();
    }

    private void verifyRows() {
        assertThat(db.queryForObject("select count(*) from orders where customer_id=? and idempotency_key=?",
                Long.class, customer.getId(), key)).isEqualTo(1);
        assertThat(db.queryForList("""
                select i.subtotal from order_items i join orders o on i.order_id=o.id
                where o.customer_id=? and o.idempotency_key=? and o.total=400 and o.status='PLACED'
                order by i.line_number
                """, Integer.class, customer.getId(), key)).containsExactly(300, 100);
    }

    @Test
    void createsAndReplaysOnlyTheSameOrderForThatCustomer() throws Exception {
        String first = send(token, key, body).andExpect(status().isCreated())
                .andExpect(jsonPath("$.customerId").value(customer.getId().toString()))
                .andExpect(jsonPath("$.restaurantId").value(owner.getId().toString()))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(400.0))
                .andExpect(jsonPath("$.items[0].subtotal").value(300.0))
                .andReturn().getResponse().getContentAsString();
        send(token, key, body).andExpect(status().isOk()).andExpect(content().string(first));
        send(token, key, body.replace("Burger", "Salad"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.status").value(409));
        User other = account(UserRole.CUSTOMER);
        send(tokens.issue(other), key, body).andExpect(status().isCreated())
                .andExpect(jsonPath("$.customerId").value(other.getId().toString()));
        verifyRows();
    }

    @Test
    void rejectsInvalidItemsHeadersAndUnknownRestaurants() throws Exception {
        String empty = """
                {"restaurantId":"%s","items":[]}
                """.formatted(owner.getId());
        for (String invalid : List.of(empty, body.replace(":2,", ":0,"), body.replace(":2,", ":1.5,"),
                body.replace("150.00", "-1"), body.replace("150.00", "0"), body.replace("150.00", "1.234"),
                body.replace("150.00", "9999999999.99"), body.replace("Burger", " "))) {
            send(token, key, invalid).andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        }
        send(token, null, body).andExpect(status().isBadRequest());
        send(token, " ", body).andExpect(status().isBadRequest());
        send(token, key, body.replace(owner.getId().toString(), UUID.randomUUID().toString()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.status").value(404));
        assertThat(db.queryForObject("select count(*) from orders where customer_id=?", Long.class, customer.getId()))
                .isZero();
    }

    @Test
    void requiresAuthenticatedCustomer() throws Exception {
        send(null, key, body).andExpect(status().isUnauthorized());
        send("invalid", key, body).andExpect(status().isUnauthorized());
        for (UserRole role : List.of(UserRole.ADMIN, UserRole.RESTAURANT, UserRole.RIDER)) {
            send(tokens.issue(account(role)), key, body).andExpect(status().isForbidden());
        }
    }

    @Test
    void simultaneousRetriesCreateOneOrderAndOneSetOfItems() throws Exception {
        int clients = 6;
        var start = new CyclicBarrier(clients);
        try (var pool = Executors.newFixedThreadPool(clients)) {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < clients; i++) {
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    var response = send(token, key, body).andReturn().getResponse();
                    return response.getStatus();
                }));
            }
            List<Integer> statuses = new ArrayList<>();
            for (var result : results) {
                statuses.add(result.get(20, TimeUnit.SECONDS));
            }
            assertThat(statuses).containsExactlyInAnyOrder(201, 200, 200, 200, 200, 200);
        }
        verifyRows();
    }
}
