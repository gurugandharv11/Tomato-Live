package com.tomato.live.evaluation.controller;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.restaurant.entity.MenuItem;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.MenuItemRepository;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.rider.entity.Rider;
import com.tomato.live.rider.entity.RiderStatus;
import com.tomato.live.rider.repository.RiderRepository;
import com.tomato.live.security.JwtService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Mandatory automated evaluation hook.
 * Strictly disabled in production unless EVAL_MODE=true.
 */
@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "app.eval.mode", havingValue = "true")
@Tag(name = "Evaluation Hooks", description = "Automated evaluation actor provisioning (EVAL_MODE=true only)")
public class EvalController {

    private final UserRepository userRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final MenuItemRepository menuItemRepository;
    private final RiderRepository riderRepository;
    private final RiderLocationStore locationStore;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public EvalController(UserRepository userRepository,
                          CustomerRepository customerRepository,
                          RestaurantRepository restaurantRepository,
                          MenuItemRepository menuItemRepository,
                          RiderRepository riderRepository,
                          RiderLocationStore locationStore,
                          PasswordEncoder passwordEncoder,
                          JwtService jwtService) {
        this.userRepository = userRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.menuItemRepository = menuItemRepository;
        this.riderRepository = riderRepository;
        this.locationStore = locationStore;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @PostMapping("/actors")
    @Transactional
    @Operation(summary = "Provision evaluation riders, restaurants, and customers with valid JWTs")
    public ResponseEntity<EvalActorsResponse> createActors(@Valid @RequestBody EvalActorsRequest request) {
        double baseLat = request.near() != null ? request.near().lat() : 28.6139;
        double baseLng = request.near() != null ? request.near().lng() : 77.2090;
        int capacity = request.riderCapacity() != null ? request.riderCapacity() : 2;
        String batch = UUID.randomUUID().toString().substring(0, 8);
        String hashedPassword = passwordEncoder.encode("EvalPass!123");
        Instant now = Instant.now();

        List<RiderActor> riders = new ArrayList<>();
        for (int i = 0; i < request.riders(); i++) {
            UUID userId = UUID.randomUUID();
            User user = userRepository.save(new User(userId, "eval-rider-" + batch + "-" + i + "@tomato.live", hashedPassword, "Eval Rider " + i, Role.RIDER));
            double lat = baseLat + (i % 5) * 0.0012;
            double lng = baseLng + (i / 5) * 0.0012;
            Rider rider = new Rider(UUID.randomUUID(), userId, "BIKE", capacity, RiderStatus.ONLINE);
            rider.setLastLocation(lat, lng, now);
            riderRepository.save(rider);
            // Seed initial coordinates in Redis GEO safely
            try {
                locationStore.updateLocation(rider.getId(), lat, lng, now);
            } catch (Exception ignored) {}
            String token = jwtService.generateToken(user.getId(), user.getEmail(), Role.RIDER, rider.getId());
            riders.add(new RiderActor(rider.getId().toString(), token, capacity));
        }

        List<SimpleActor> restaurants = new ArrayList<>();
        for (int i = 0; i < request.restaurants(); i++) {
            UUID userId = UUID.randomUUID();
            User user = userRepository.save(new User(userId, "eval-rest-" + batch + "-" + i + "@tomato.live", hashedPassword, "Eval Kitchen " + i, Role.RESTAURANT));
            double lat = baseLat + (i % 4) * 0.0008;
            double lng = baseLng + (i / 4) * 0.0008;
            Restaurant restaurant = new Restaurant(UUID.randomUUID(), userId, "Eval Kitchen " + batch + "-" + i, "Evaluation District", lat, lng, "Multi-Cuisine");
            restaurantRepository.save(restaurant);
            // Seed a standard menu item so evaluators can place orders immediately
            menuItemRepository.save(new MenuItem(UUID.randomUUID(), restaurant.getId(), "Signature Thali", "Evaluation dish", new BigDecimal("250.00")));
            String token = jwtService.generateToken(user.getId(), user.getEmail(), Role.RESTAURANT, restaurant.getId());
            restaurants.add(new SimpleActor(restaurant.getId().toString(), token));
        }

        List<SimpleActor> customers = new ArrayList<>();
        for (int i = 0; i < request.customers(); i++) {
            UUID userId = UUID.randomUUID();
            User user = userRepository.save(new User(userId, "eval-cust-" + batch + "-" + i + "@tomato.live", hashedPassword, "Eval Customer " + i, Role.CUSTOMER));
            Customer customer = new Customer(UUID.randomUUID(), userId, "+919999999999", "Evaluation Block " + i, baseLat + 0.008, baseLng + 0.008);
            customerRepository.save(customer);
            String token = jwtService.generateToken(user.getId(), user.getEmail(), Role.CUSTOMER, customer.getId());
            customers.add(new SimpleActor(customer.getId().toString(), token));
        }

        return ResponseEntity.ok(new EvalActorsResponse(riders, restaurants, customers));
    }

    public record EvalActorsRequest(
            @Min(0) @Max(200) int riders,
            @Min(0) @Max(100) int restaurants,
            @Min(0) @Max(200) int customers,
            Coordinates near,
            @JsonAlias({"rider_capacity", "riderCapacity"})
            @Min(1) @Max(10) Integer riderCapacity
    ) {}

    public record Coordinates(@NotNull double lat, @NotNull double lng) {}

    public record EvalActorsResponse(
            List<RiderActor> riders,
            List<SimpleActor> restaurants,
            List<SimpleActor> customers
    ) {}

    public record RiderActor(String id, String token, int capacity) {}
    public record SimpleActor(String id, String token) {}
}
