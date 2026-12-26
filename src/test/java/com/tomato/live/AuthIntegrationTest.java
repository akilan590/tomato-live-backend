package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.dto.LoginRequest;
import com.tomato.live.dto.RegisterRequest;
import com.tomato.live.entity.User;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.UserRepository;
import com.tomato.live.security.JwtService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(AuthIntegrationTest.RoleProbe.class)
@ActiveProfiles("dev")
@Transactional
@EnabledIfEnvironmentVariable(named = "RUN_DB_TESTS", matches = "true")
class AuthIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired BCryptPasswordEncoder encoder;
    @Autowired JwtService tokens;

    private final String email = UUID.randomUUID() + "@example.org";

    @Test
    void evaluationIsAbsentByDefault() throws Exception {
        mvc.perform(post("/api/eval/actors").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/health")).andExpect(status().isOk());
    }
    private final String password = UUID.randomUUID().toString();

    private ResultActions send(String path, Object body) throws Exception {
        return mvc.perform(post("/api/auth/" + path).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)));
    }

    @Test
    void registersHashesAndLogsIn() throws Exception {
        var request = new RegisterRequest("Alex", email, password, null);
        send("register", request).andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("CUSTOMER"))
                .andExpect(jsonPath("$.passwordHash").doesNotExist());
        User saved = users.findByEmail(email).orElseThrow();
        assertThat(encoder.matches(password, saved.getPasswordHash())).isTrue();

        send("register", new RegisterRequest("Alex", email.toUpperCase(java.util.Locale.ROOT), password, null))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.status").value(409));
        send("login", new LoginRequest(email, UUID.randomUUID().toString()))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.status").value(401));

        var result = send("login", new LoginRequest(email, password))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user.id").value(saved.getId().toString()))
                .andExpect(jsonPath("$.user.passwordHash").doesNotExist())
                .andReturn();
        String token = json.readTree(result.getResponse().getContentAsByteArray()).get("token").asText();
        mvc.perform(get("/api/health").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"))
                .andExpect(header().doesNotExist("Set-Cookie"));
        mvc.perform(get("/api/health").header("Authorization", "Bearer " + token + "x"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void rejectsMissingAuthenticationAndUnknownAccounts() throws Exception {
        mvc.perform(get("/api/health")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
        send("login", new LoginRequest(email, password)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid email or password"));
    }

    @Test
    void rejectsInvalidFieldsAndRoleSelection() throws Exception {
        for (UserRole role : UserRole.values()) {
            send("register", new RegisterRequest("Alex", email, password, role))
                    .andExpect(status().isBadRequest());
        }
        send("register", new RegisterRequest(" ", email, password, null)).andExpect(status().isBadRequest());
        send("register", new RegisterRequest("Alex", "invalid", password, null)).andExpect(status().isBadRequest());
        send("register", new RegisterRequest("Alex", email, "x", null)).andExpect(status().isBadRequest());
        send("register", new RegisterRequest("Alex", email, "é".repeat(37), null)).andExpect(status().isBadRequest());
        assertThat(users.existsByEmail(email)).isFalse();
    }

    @RestController
    static class RoleProbe {
        @GetMapping({"/api/customers/probe", "/api/restaurants/probe", "/api/riders/me/probe", "/api/admin/probe"})
        String identity(@AuthenticationPrincipal Jwt jwt) {
            return jwt.getSubject();
        }
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void onlyOwnRoleCanAccessItsRoutes(UserRole role) throws Exception {
        User user = users.saveAndFlush(new User("Alex", email, encoder.encode(password), role));
        String token = tokens.issue(user);
        var paths = Map.of(UserRole.CUSTOMER, "customers", UserRole.RESTAURANT, "restaurants",
                UserRole.RIDER, "riders/me", UserRole.ADMIN, "admin");
        for (var entry : paths.entrySet()) {
            var response = mvc.perform(get("/api/" + entry.getValue() + "/probe")
                    .header("Authorization", "Bearer " + token));
            if (entry.getKey() == role) {
                response.andExpect(status().isOk()).andExpect(content().string(user.getId().toString()));
            } else {
                response.andExpect(status().isForbidden()).andExpect(jsonPath("$.status").value(403))
                        .andExpect(jsonPath("$.message").value("Access denied"));
            }
        }
    }
}
