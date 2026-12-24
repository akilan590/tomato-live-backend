package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tomato.live.dto.LoginRequest;
import com.tomato.live.dto.LoginResponse;
import com.tomato.live.dto.RegisterRiderRequest;
import com.tomato.live.dto.RiderResponse;
import com.tomato.live.entity.Rider;
import com.tomato.live.entity.User;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.RiderRepository;
import com.tomato.live.repository.UserRepository;
import com.tomato.live.security.JwtService;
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
        db.update("update riders set active=false where id=?", user.getId());
        entityManager.clear();
        availability(bearer(user), "{\"available\":true}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));
        assertThat(riders.findById(user.getId()).orElseThrow().isAvailable()).isFalse();
    }
}
