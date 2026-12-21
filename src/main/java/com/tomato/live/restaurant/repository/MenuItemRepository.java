package com.tomato.live.restaurant.repository;

import com.tomato.live.restaurant.entity.MenuItem;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MenuItemRepository extends JpaRepository<MenuItem, UUID> {
    List<MenuItem> findByRestaurantIdAndAvailableTrueOrderByNameAsc(UUID restaurantId);
    Optional<MenuItem> findByIdAndRestaurantId(UUID id, UUID restaurantId);
    Optional<MenuItem> findFirstByRestaurantIdAndNameIgnoreCase(UUID restaurantId, String name);
}
