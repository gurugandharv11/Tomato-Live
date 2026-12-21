package com.tomato.live.config;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.restaurant.entity.MenuItem;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.MenuItemRepository;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.rider.entity.Rider;
import com.tomato.live.rider.entity.RiderStatus;
import com.tomato.live.rider.repository.RiderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Seeds convenient demo accounts in dev profile only (never in prod or test).
 */
@Component
@Profile("dev")
public class DevDataSeeder implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(DevDataSeeder.class);

    private final UserRepository userRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final MenuItemRepository menuItemRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;

    public DevDataSeeder(UserRepository userRepository,
                         CustomerRepository customerRepository,
                         RestaurantRepository restaurantRepository,
                         MenuItemRepository menuItemRepository,
                         RiderRepository riderRepository,
                         PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.menuItemRepository = menuItemRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    @Transactional
    public void run(String... args) {
        if (userRepository.existsByEmailIgnoreCase("admin@tomato.live")) {
            return;
        }
        String pw = passwordEncoder.encode("DemoPass!123");

        userRepository.save(new User(UUID.randomUUID(), "admin@tomato.live", pw, "Ops Admin", Role.ADMIN));

        UUID custUserId = UUID.randomUUID();
        userRepository.save(new User(custUserId, "customer@tomato.live", pw, "Aarav Sharma", Role.CUSTOMER));
        customerRepository.save(new Customer(UUID.randomUUID(), custUserId, "+919876543210", "Khan Market, New Delhi", 28.6001, 77.2270));

        UUID restUserId = UUID.randomUUID();
        userRepository.save(new User(restUserId, "kitchen@tomato.live", pw, "Saffron Hearth", Role.RESTAURANT));
        Restaurant rest = restaurantRepository.save(new Restaurant(
                UUID.randomUUID(), restUserId, "Saffron Hearth Kitchen", "Connaught Place Block B, New Delhi",
                28.6315, 77.2167, "North Indian Woodfire"));
        menuItemRepository.save(new MenuItem(UUID.randomUUID(), rest.getId(), "Butter Chicken Bowl", "Smoked tomato gravy with garlic naan", new BigDecimal("250.00")));
        menuItemRepository.save(new MenuItem(UUID.randomUUID(), rest.getId(), "Charred Paneer Tikka", "Mint chutney and pickled shallots", new BigDecimal("220.00")));
        menuItemRepository.save(new MenuItem(UUID.randomUUID(), rest.getId(), "Heirloom Dal Makhani", "Slow-simmered 18 hours over charcoal", new BigDecimal("195.00")));

        UUID riderUserId = UUID.randomUUID();
        userRepository.save(new User(riderUserId, "rider@tomato.live", pw, "Kabir Verma", Role.RIDER));
        riderRepository.save(new Rider(UUID.randomUUID(), riderUserId, "BIKE", 2, RiderStatus.OFFLINE));

        log.info("Seeded dev demo accounts (password: DemoPass!123): admin@tomato.live, customer@tomato.live, kitchen@tomato.live, rider@tomato.live");
    }
}
