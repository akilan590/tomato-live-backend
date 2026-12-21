package com.tomato.live.repository;

import com.tomato.live.entity.Order;
import com.tomato.live.entity.OrderStatus;
import com.tomato.live.entity.Restaurant;
import com.tomato.live.entity.Rider;
import com.tomato.live.entity.RiderAvailability;
import com.tomato.live.entity.User;
import com.tomato.live.entity.UserRole;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(showSql = false)
@ActiveProfiles("dev")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "RUN_DB_TESTS", matches = "true")
class CoreRepositoryTest {
    @Autowired private UserRepository users;
    @Autowired private RestaurantRepository restaurants;
    @Autowired private RiderRepository riders;
    @Autowired private OrderRepository orders;
    @Autowired private EntityManager entityManager;

    private User account(UserRole role) {
        return users.save(new User("Test", UUID.randomUUID() + "@example.org", UUID.randomUUID().toString(), role));
    }

    @Test
    void reloadsProfilesAndAnUnassignedOrder() {
        User customer = account(UserRole.CUSTOMER);
        User owner = account(UserRole.RESTAURANT);
        User courier = account(UserRole.RIDER);
        Restaurant restaurant = restaurants.save(new Restaurant(owner, "Kitchen", 13.08, 80.27));
        riders.save(new Rider(courier, 2));
        Order order = orders.saveAndFlush(new Order(customer, restaurant, new BigDecimal("199.50")));
        entityManager.clear();

        Rider rider = riders.findById(courier.getId()).orElseThrow();
        assertThat(rider.getName()).isEqualTo(courier.getName());
        assertThat(rider.getAvailability()).isEqualTo(RiderAvailability.OFFLINE);
        assertThat(rider.getLastLocationUpdate()).isNull();

        Order saved = orders.findById(order.getId()).orElseThrow();
        assertThat(saved.getCustomer().getId()).isEqualTo(customer.getId());
        assertThat(saved.getRestaurant().getId()).isEqualTo(owner.getId());
        assertThat(saved.getRider()).isNull();
        assertThat(saved.getStatus()).isEqualTo(OrderStatus.PLACED);
        assertThat(saved.getTotal()).isEqualByComparingTo("199.50");
        assertThat(saved.getCreatedAt()).isNotNull();
        assertThat(saved.getUpdatedAt()).isNotNull();
    }

    @Test
    void rejectsDuplicateEmail() {
        User customer = account(UserRole.CUSTOMER);
        users.flush();
        User duplicate = new User("Other", customer.getEmail().toUpperCase(java.util.Locale.ROOT),
                UUID.randomUUID().toString(), UserRole.CUSTOMER);
        assertThatThrownBy(() -> users.saveAndFlush(duplicate))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void rejectsZeroCapacity() {
        Rider rider = new Rider(account(UserRole.RIDER), 0);
        assertThatThrownBy(() -> riders.saveAndFlush(rider))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void rejectsMissingRestaurant() {
        Restaurant missing = restaurants.getReferenceById(UUID.randomUUID());
        Order order = new Order(account(UserRole.CUSTOMER), missing, BigDecimal.TEN);
        assertThatThrownBy(() -> orders.saveAndFlush(order))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
