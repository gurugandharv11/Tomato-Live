package com.tomato.live.auth.service;

import com.tomato.live.auth.dto.AuthResponse;
import com.tomato.live.auth.dto.LoginRequest;
import com.tomato.live.auth.dto.RegisterRequest;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.common.exception.ApiException;
import com.tomato.live.customer.entity.Customer;
import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.rider.entity.Rider;
import com.tomato.live.rider.entity.RiderStatus;
import com.tomato.live.rider.repository.RiderRepository;
import com.tomato.live.security.JwtService;
import com.tomato.live.security.UserPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(UserRepository userRepository,
                       CustomerRepository customerRepository,
                       RestaurantRepository restaurantRepository,
                       RiderRepository riderRepository,
                       PasswordEncoder passwordEncoder,
                       JwtService jwtService) {
        this.userRepository = userRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public AuthResponse register(RegisterRequest req) {
        if (req.role() == Role.ADMIN) {
            throw ApiException.forbidden(
                    "PRIVILEGED_ROLE_FORBIDDEN",
                    "ADMIN accounts cannot be created through public registration"
            );
        }
        if (userRepository.existsByEmailIgnoreCase(req.email())) {
            throw ApiException.conflict("EMAIL_EXISTS", "An account with this email already exists");
        }

        UUID userId = UUID.randomUUID();
        User user = new User(
                userId,
                req.email(),
                passwordEncoder.encode(req.password()),
                req.fullName(),
                req.role()
        );
        userRepository.save(user);

        UUID actorId = switch (req.role()) {
            case CUSTOMER -> {
                Customer customer = new Customer(
                        UUID.randomUUID(),
                        userId,
                        req.phone(),
                        req.address() != null ? req.address() : "Connaught Place, New Delhi",
                        req.lat() != null ? req.lat() : 28.6139,
                        req.lng() != null ? req.lng() : 77.2090
                );
                yield customerRepository.save(customer).getId();
            }
            case RESTAURANT -> {
                Restaurant restaurant = new Restaurant(
                        UUID.randomUUID(),
                        userId,
                        req.restaurantName() != null && !req.restaurantName().isBlank() ? req.restaurantName() : req.fullName(),
                        req.address() != null ? req.address() : "Central Kitchen, New Delhi",
                        req.lat() != null ? req.lat() : 28.6139,
                        req.lng() != null ? req.lng() : 77.2090,
                        req.cuisineType() != null ? req.cuisineType() : "North Indian"
                );
                yield restaurantRepository.save(restaurant).getId();
            }
            case RIDER -> {
                Rider rider = new Rider(
                        UUID.randomUUID(),
                        userId,
                        req.vehicleType() != null ? req.vehicleType() : "BIKE",
                        req.capacity() != null ? req.capacity() : 2,
                        RiderStatus.OFFLINE
                );
                yield riderRepository.save(rider).getId();
            }
            case ADMIN -> userId;
        };

        String token = jwtService.generateToken(user.getId(), user.getEmail(), user.getRole(), actorId);
        return new AuthResponse(token, user.getId(), actorId, user.getEmail(), user.getFullName(), user.getRole());
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest req) {
        User user = userRepository.findByEmailIgnoreCase(req.email())
                .orElseThrow(() -> ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password"));

        if (!passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            throw ApiException.unauthorized("INVALID_CREDENTIALS", "Invalid email or password");
        }

        UUID actorId = resolveActorId(user);
        String token = jwtService.generateToken(user.getId(), user.getEmail(), user.getRole(), actorId);
        return new AuthResponse(token, user.getId(), actorId, user.getEmail(), user.getFullName(), user.getRole());
    }

    @Transactional(readOnly = true)
    public AuthResponse me(UserPrincipal principal) {
        User user = userRepository.findById(principal.userId())
                .orElseThrow(() -> ApiException.notFound("USER_NOT_FOUND", "User not found"));
        return new AuthResponse(null, user.getId(), resolveActorId(user), user.getEmail(), user.getFullName(), user.getRole());
    }

    public UUID resolveActorId(User user) {
        return switch (user.getRole()) {
            case CUSTOMER -> customerRepository.findByUserId(user.getId()).map(Customer::getId).orElse(user.getId());
            case RESTAURANT -> restaurantRepository.findByUserId(user.getId()).map(Restaurant::getId).orElse(user.getId());
            case RIDER -> riderRepository.findByUserId(user.getId()).map(Rider::getId).orElse(user.getId());
            case ADMIN -> user.getId();
        };
    }
}
