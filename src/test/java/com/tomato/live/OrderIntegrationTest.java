package com.tomato.live;

import com.tomato.live.entity.Restaurant;
import com.tomato.live.entity.User;
import com.tomato.live.entity.UserRole;
import com.tomato.live.repository.RestaurantRepository;
import com.tomato.live.repository.UserRepository;
import com.tomato.live.security.JwtService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("dev")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@EnabledIfEnvironmentVariable(named = "RUN_DB_TESTS", matches = "true")
class OrderIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired JwtService tokens;
    @Autowired UserRepository users;
    @Autowired RestaurantRepository restaurants;
    @Autowired TransactionTemplate transaction;
    @Autowired JdbcTemplate db;

    private final List<UUID> accounts = new ArrayList<>();
    private final String key = UUID.randomUUID().toString();
    private User customer;
    private User owner;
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
            db.update("delete from order_items where order_id in (select id from orders where restaurant_id=?)", owner.getId());
            db.update("delete from orders where restaurant_id=?", owner.getId());
            restaurants.deleteById(owner.getId());
            users.deleteAllById(accounts);
        });
    }

    private ResultActions send(String jwt, String requestKey, String payload) throws Exception {
        var request = post("/api/orders").contentType(MediaType.APPLICATION_JSON).content(payload);
        if (jwt != null) request.header("Authorization", "Bearer " + jwt);
        if (requestKey != null) request.header("Idempotency-Key", requestKey);
        return mvc.perform(request);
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
