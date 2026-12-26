package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tomato.live.dto.LoginRequest;
import com.tomato.live.dto.LoginResponse;
import com.tomato.live.dto.RegisterRiderRequest;
import com.tomato.live.dto.RiderLocationResponse;
import com.tomato.live.dto.RiderResponse;
import com.tomato.live.entity.OrderStatus;
import com.tomato.live.entity.Restaurant;
import com.tomato.live.entity.Rider;
import com.tomato.live.entity.User;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.RestaurantRepository;
import com.tomato.live.repository.RiderRepository;
import com.tomato.live.repository.UserRepository;
import com.tomato.live.security.JwtService;
import com.tomato.live.service.RiderService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("dev")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@EnabledIfEnvironmentVariable(named = "RUN_DB_TESTS", matches = "true")
@Transactional
class RiderIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JwtService tokens;
    @Autowired UserRepository users;
    @Autowired RiderRepository riders;
    @Autowired RiderService riderService;
    @Autowired RestaurantRepository restaurants;
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate db;

    private final String email = UUID.randomUUID() + "@example.org";
    private final String password = UUID.randomUUID().toString();
    private String admin;

    private User account(UserRole role) {
        return users.saveAndFlush(new User("Test", UUID.randomUUID() + "@example.org", UUID.randomUUID().toString(), role));
    }

    @BeforeEach
    void setup() {
        admin = bearer(account(UserRole.ADMIN));
    }

    private String bearer(User user) {
        return "Bearer " + tokens.issue(user);
    }

    private User riderAccount() {
        User user = account(UserRole.RIDER);
        riders.saveAndFlush(new Rider(user, 2));
        return user;
    }

    private User onlineAvailableRider(int capacity) throws Exception {
        User user = account(UserRole.RIDER);
        riders.saveAndFlush(new Rider(user, capacity));
        availability(bearer(user), "{\"available\":true}").andExpect(status().isOk());
        ping(user, "{\"latitude\":13.08,\"longitude\":80.27}").andExpect(status().isOk());
        return user;
    }

    private void seedOrders(UUID riderId, OrderStatus... statuses) {
        User customer = account(UserRole.CUSTOMER);
        User owner = account(UserRole.RESTAURANT);
        restaurants.saveAndFlush(new Restaurant(owner, "Kitchen", 13.08, 80.27));
        for (OrderStatus status : statuses) {
            db.update("""
                    insert into orders (id, customer_id, restaurant_id, rider_id, status, total,
                                        idempotency_key, version, created_at, updated_at)
                    values (?, ?, ?, ?, ?, 100, ?, 0, now(), now())
                    """, UUID.randomUUID(), customer.getId(), owner.getId(), riderId, status.name(),
                    UUID.randomUUID().toString());
        }
    }

    @Test
    void eligibleUntilRiderOptsOut() throws Exception {
        User rider = onlineAvailableRider(2);
        assertThat(riderService.isEligibleForDispatch(rider.getId())).isTrue();
        availability(bearer(rider), "{\"available\":false}").andExpect(status().isOk());
        assertThat(riderService.isEligibleForDispatch(rider.getId())).isFalse();
    }

    @Test
    void missingRiderOrMissingLocationIsIneligible() throws Exception {
        assertThat(riderService.isEligibleForDispatch(UUID.randomUUID())).isFalse();
        User rider = riderAccount();
        availability(bearer(rider), "{\"available\":true}").andExpect(status().isOk());
        assertThat(riderService.isEligibleForDispatch(rider.getId())).isFalse();
    }

    @Test
    void staleLocationBlocksEligibilityUntilNextPing() throws Exception {
        User rider = onlineAvailableRider(2);
        Instant lastPing = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MICROS);
        db.update("update rider_locations set updated_at=? where rider_id=?", Timestamp.from(lastPing), rider.getId());
        assertThat(riderService.isEligibleForDispatch(rider.getId())).isFalse();
        ping(rider, "{\"latitude\":13.08,\"longitude\":80.27}").andExpect(status().isOk());
        assertThat(riderService.isEligibleForDispatch(rider.getId())).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"DELIVERED", "CANCELLED"})
    void terminalOrdersDoNotUseCapacity(OrderStatus terminal) throws Exception {
        UUID id = onlineAvailableRider(1).getId();
        seedOrders(id, terminal, terminal);
        assertThat(riderService.isEligibleForDispatch(id)).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"DELIVERED", "CANCELLED"}, mode = EnumSource.Mode.EXCLUDE)
    void eachNonterminalOrderUsesOneSlot(OrderStatus active) throws Exception {
        UUID id = onlineAvailableRider(2).getId();
        seedOrders(id, active, OrderStatus.CANCELLED, OrderStatus.DELIVERED);
        seedOrders(riderAccount().getId(), OrderStatus.READY);
        assertThat(riderService.isEligibleForDispatch(id)).isTrue();
        seedOrders(id, active);
        assertThat(riderService.isEligibleForDispatch(id)).isFalse();
    }

    @Test
    void finishingAnOrderRestoresCapacityWithoutTogglingAvailability() throws Exception {
        UUID id = onlineAvailableRider(1).getId();
        seedOrders(id, OrderStatus.PICKED_UP);
        assertThat(riderService.isEligibleForDispatch(id)).isFalse();

        db.update("update orders set status='DELIVERED' where rider_id=?", id);
        assertThat(riderService.isEligibleForDispatch(id)).isTrue();
    }

    @Test
    void respectsCustomCapacityAndOverCapacity() throws Exception {
        UUID id = onlineAvailableRider(1).getId();
        seedOrders(id, OrderStatus.READY);
        assertThat(riderService.isEligibleForDispatch(id)).isFalse();
        seedOrders(id, OrderStatus.PICKED_UP);
        assertThat(riderService.isEligibleForDispatch(id)).isFalse();
    }

    private ResultActions ping(User rider, String body) throws Exception {
        return mvc.perform(post("/api/riders/me/location").header("Authorization", bearer(rider))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions location(String authorization, UUID riderId) throws Exception {
        return mvc.perform(get("/api/riders/{id}/location", riderId).header("Authorization", authorization));
    }

    @Test
    void storesOnlyLatestCoordinatesAndLeavesProfileUnchanged() throws Exception {
        User rider = riderAccount();
        UUID id = rider.getId();
        var before = riders.findById(id).orElseThrow().getUpdatedAt();
        location(bearer(rider), id).andExpect(status().isNotFound());
        var first = ping(rider, "{\"latitude\":13.0827,\"longitude\":80.2707}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.riderId").value(id.toString()))
                .andExpect(jsonPath("$.online").value(true)).andReturn().getResponse();
        var previous = json.readValue(first.getContentAsByteArray(), RiderLocationResponse.class);
        Instant earlierPing = previous.updatedAt().minusSeconds(5);
        db.update("update rider_locations set updated_at=? where rider_id=?", Timestamp.from(earlierPing), id);
        var latest = ping(rider, "{\"latitude\":-90,\"longitude\":180}")
                .andExpect(status().isOk()).andReturn().getResponse();
        var current = json.readValue(latest.getContentAsByteArray(), RiderLocationResponse.class);
        assertThat(current.updatedAt()).isAfter(earlierPing);
        entityManager.clear();
        location(bearer(rider), id).andExpect(status().isOk())
                .andExpect(jsonPath("$.latitude").value(-90.0)).andExpect(jsonPath("$.longitude").value(180.0))
                .andExpect(content().json(latest.getContentAsString()));
        location(admin, id).andExpect(status().isOk()).andExpect(content().json(latest.getContentAsString()));
        assertThat(db.queryForObject("select count(*) from rider_locations where rider_id=?", Long.class, id)).isOne();
        Rider profile = riders.findById(id).orElseThrow();
        assertThat(profile.getUpdatedAt()).isEqualTo(before);
        assertThat(profile.getLatitude()).isNull();
        assertThat(profile.getLongitude()).isNull();
        assertThat(profile.getLastLocationUpdate()).isNull();
        assertThat(profile.isAvailable()).isFalse();
    }

    @Test
    void staleLocationStaysReadableAndStationaryPingRestoresOnlineStatus() throws Exception {
        User rider = riderAccount();
        UUID id = rider.getId();
        String coordinates = "{\"latitude\":90,\"longitude\":-180}";
        ping(rider, coordinates).andExpect(status().isOk());
        db.update("update rider_locations set updated_at=clock_timestamp() - interval '61 seconds' where rider_id=?", id);
        location(admin, id).andExpect(status().isOk()).andExpect(jsonPath("$.online").value(false))
                .andExpect(jsonPath("$.latitude").value(90.0));
        ping(rider, coordinates).andExpect(status().isOk()).andExpect(jsonPath("$.online").value(true));
        entityManager.clear();
        location(bearer(rider), id).andExpect(jsonPath("$.online").value(true));
    }

    @Test
    void rejectsInvalidCoordinatesAndUntrustedIdentity() throws Exception {
        User rider = riderAccount();
        for (String invalid : List.of("{}", "{\"latitude\":1}", "{\"latitude\":null,\"longitude\":0}",
                "{\"latitude\":90.01,\"longitude\":0}", "{\"latitude\":-91,\"longitude\":0}",
                "{\"latitude\":0,\"longitude\":180.01}", "{\"latitude\":0,\"longitude\":-181}",
                "{\"latitude\":0,\"longitude\":0,\"riderId\":\"" + UUID.randomUUID() + "\"}")) {
            ping(rider, invalid).andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        }
        location(admin, rider.getId()).andExpect(status().isNotFound());
    }

    @Test
    void restrictsLocationAccessToTheOwnerAndReadOnlyAdmins() throws Exception {
        User rider = riderAccount();
        UUID id = rider.getId();
        String coordinates = "{\"latitude\":0,\"longitude\":0}";
        mvc.perform(post("/api/riders/me/location").contentType(MediaType.APPLICATION_JSON).content(coordinates))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/riders/{id}/location", id)).andExpect(status().isUnauthorized());
        ping(rider, coordinates).andExpect(status().isOk());
        mvc.perform(post("/api/riders/me/location").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content(coordinates)).andExpect(status().isForbidden());
        for (UserRole role : List.of(UserRole.CUSTOMER, UserRole.RESTAURANT)) {
            User actor = account(role);
            ping(actor, coordinates).andExpect(status().isForbidden());
            location(bearer(actor), id).andExpect(status().isForbidden());
        }
        location(bearer(riderAccount()), id).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
    }

    @Test
    void inactiveRiderCannotOverwriteLastLocation() throws Exception {
        User rider = riderAccount();
        ping(rider, "{\"latitude\":10,\"longitude\":20}").andExpect(status().isOk());
        db.update("update riders set active=false where id=?", rider.getId());
        entityManager.clear();
        ping(rider, "{\"latitude\":50,\"longitude\":60}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));
        location(admin, rider.getId()).andExpect(jsonPath("$.latitude").value(10.0));
    }

    private ResultActions register(String address, Integer capacity) throws Exception {
        var request = new RegisterRiderRequest("Sam", address, password, "Bike", capacity);
        return mvc.perform(post("/api/riders").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(request)));
    }

    private ResultActions availability(String authorization, String body) throws Exception {
        return mvc.perform(patch("/api/riders/me/availability").header("Authorization", authorization)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void adminRegistersRiderWhoCanLogInAndToggleAvailability() throws Exception {
        var response = register(email, null).andExpect(status().isCreated())
                .andExpect(jsonPath("$.user.role").value("RIDER"))
                .andExpect(jsonPath("$.user.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.vehicleType").value("Bike"))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.capacity").value(2))
                .andExpect(jsonPath("$.createdAt").isNotEmpty())
                .andExpect(jsonPath("$.updatedAt").isNotEmpty()).andReturn().getResponse();
        RiderResponse profile = json.readValue(response.getContentAsByteArray(), RiderResponse.class);
        assertThat(profile.id()).isEqualTo(profile.user().id());
        entityManager.clear();

        var login = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(new LoginRequest(email, password))))
                .andExpect(status().isOk()).andReturn().getResponse();
        String rider = "Bearer " + json.readValue(login.getContentAsByteArray(), LoginResponse.class).token();
        mvc.perform(get("/api/riders/me").header("Authorization", rider))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(profile.id().toString()));
        availability(rider, "{\"available\":true}").andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true));
        entityManager.clear();
        mvc.perform(get("/api/riders/{id}", profile.id()).header("Authorization", admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(true));
        Rider saved = riders.findById(profile.id()).orElseThrow();
        assertThat(saved.getUpdatedAt()).isAfter(profile.updatedAt());
        assertThat(saved.getLastLocationUpdate()).isNull();
        availability(rider, "{\"available\":false}").andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(false));
    }

    @Test
    void registrationRejectsInvalidDetailsAndServerManagedFields() throws Exception {
        var request = new RegisterRiderRequest("Sam", email, password, "Bike", 2);
        for (String field : List.of("userId", "role", "active", "available")) {
            ObjectNode payload = json.valueToTree(request);
            payload.put(field, "unexpected");
            mvc.perform(post("/api/riders").header("Authorization", admin)
                            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        }
        var invalid = new RegisterRiderRequest("Sam", email, password, "  ", 2);
        mvc.perform(post("/api/riders").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(invalid)))
                .andExpect(status().isBadRequest());
        assertThat(users.existsByEmail(email)).isFalse();
    }

    @Test
    void rejectsDuplicateAndInvalidRegistration() throws Exception {
        register(email, 0).andExpect(status().isBadRequest());
        register(email, 4).andExpect(status().isCreated()).andExpect(jsonPath("$.capacity").value(4));
        register(email.toUpperCase(Locale.ROOT), 2).andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));
        assertThat(riders.findById(users.findByEmail(email).orElseThrow().getId()).orElseThrow().getCapacity())
                .isEqualTo(4);
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"CUSTOMER", "RESTAURANT", "RIDER"})
    void onlyAdminCanRegisterOrLookUpById(UserRole role) throws Exception {
        String actor = bearer(account(role));
        mvc.perform(post("/api/riders").header("Authorization", actor)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/riders/{id}", UUID.randomUUID()).header("Authorization", actor))
                .andExpect(status().isForbidden());
    }

    @Test
    void selfServiceRequiresRiderAndExistingProfile() throws Exception {
        mvc.perform(get("/api/riders/me")).andExpect(status().isUnauthorized());
        mvc.perform(patch("/api/riders/me/availability").contentType(MediaType.APPLICATION_JSON)
                .content("{\"available\":true}")).andExpect(status().isUnauthorized());
        for (String actor : List.of(admin, bearer(account(UserRole.CUSTOMER)), bearer(account(UserRole.RESTAURANT)))) {
            mvc.perform(get("/api/riders/me").header("Authorization", actor)).andExpect(status().isForbidden());
            availability(actor, "{\"available\":true}").andExpect(status().isForbidden());
        }
        mvc.perform(get("/api/riders/me").header("Authorization", bearer(account(UserRole.RIDER))))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/riders/{id}", UUID.randomUUID()).header("Authorization", admin))
                .andExpect(status().isNotFound());
    }

    @Test
    void riderCannotOverrideProfileFieldsOrAnotherRider() throws Exception {
        User first = account(UserRole.RIDER);
        User second = account(UserRole.RIDER);
        riders.saveAndFlush(new Rider(first, 2));
        riders.saveAndFlush(new Rider(second, 2));
        String rider = bearer(first);
        mvc.perform(get("/api/riders/{id}", second.getId()).header("Authorization", rider))
                .andExpect(status().isForbidden());
        for (String invalid : List.of("{}", "{\"available\":null}", "{\"available\":1}", "{\"available\":\"true\"}",
                "{\"available\":true,\"capacity\":99}", "{\"available\":true,\"active\":false}",
                "{\"available\":true,\"userId\":\"" + second.getId() + "\"}")) {
            availability(rider, invalid).andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400));
        }
        availability(rider, "{\"available\":true}").andExpect(status().isOk());
        entityManager.clear();
        assertThat(riders.findById(second.getId()).orElseThrow().isAvailable()).isFalse();
    }

    @Test
    void inactiveRiderCannotBecomeAvailable() throws Exception {
        User user = account(UserRole.RIDER);
        riders.saveAndFlush(new Rider(user, 2));
        ping(user, "{\"latitude\":13.08,\"longitude\":80.27}").andExpect(status().isOk());
        db.update("update riders set active=false where id=?", user.getId());
        entityManager.clear();
        assertThat(riderService.isEligibleForDispatch(user.getId())).isFalse();
        availability(bearer(user), "{\"available\":true}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));
        assertThat(riders.findById(user.getId()).orElseThrow().isAvailable()).isFalse();
    }
}
