package com.tomato.live.restaurant.controller;

import com.tomato.live.common.exception.ApiException;
import com.tomato.live.restaurant.entity.MenuItem;
import com.tomato.live.restaurant.entity.Restaurant;
import com.tomato.live.restaurant.repository.MenuItemRepository;
import com.tomato.live.restaurant.repository.RestaurantRepository;
import com.tomato.live.security.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/restaurants")
@Tag(name = "Restaurants", description = "Restaurant discovery and menu management")
public class RestaurantController {

    private final RestaurantRepository restaurantRepository;
    private final MenuItemRepository menuItemRepository;

    public RestaurantController(RestaurantRepository restaurantRepository, MenuItemRepository menuItemRepository) {
        this.restaurantRepository = restaurantRepository;
        this.menuItemRepository = menuItemRepository;
    }

    @GetMapping
    @Operation(summary = "List open restaurants")
    public ResponseEntity<List<Restaurant>> listRestaurants() {
        return ResponseEntity.ok(restaurantRepository.findAll());
    }

    @GetMapping("/{id}/menu")
    @Operation(summary = "List menu items for a restaurant")
    public ResponseEntity<List<MenuItem>> getMenu(@PathVariable UUID id) {
        if (!restaurantRepository.existsById(id)) {
            throw ApiException.notFound("RESTAURANT_NOT_FOUND", "Restaurant not found");
        }
        return ResponseEntity.ok(menuItemRepository.findByRestaurantIdAndAvailableTrueOrderByNameAsc(id));
    }

    @PostMapping("/{id}/menu")
    @PreAuthorize("hasAnyRole('RESTAURANT', 'ADMIN')")
    @Operation(summary = "Add a menu item to a restaurant")
    public ResponseEntity<MenuItem> addMenuItem(@PathVariable UUID id,
                                                @Valid @RequestBody CreateMenuItemRequest request,
                                                @AuthenticationPrincipal UserPrincipal principal) {
        Restaurant restaurant = restaurantRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("RESTAURANT_NOT_FOUND", "Restaurant not found"));
        if (principal.role().name().equals("RESTAURANT") && !restaurant.getUserId().equals(principal.userId())) {
            throw ApiException.forbidden("FORBIDDEN", "You can only manage your own restaurant menu");
        }
        MenuItem item = new MenuItem(UUID.randomUUID(), id, request.name(), request.description(), request.price());
        return ResponseEntity.status(HttpStatus.CREATED).body(menuItemRepository.save(item));
    }

    public record CreateMenuItemRequest(
            @NotBlank String name,
            String description,
            @NotNull @DecimalMin("0.01") BigDecimal price
    ) {}
}
