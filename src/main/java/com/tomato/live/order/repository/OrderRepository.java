package com.tomato.live.order.repository;

import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID> {

    Optional<Order> findByCustomerIdAndIdempotencyKey(UUID customerId, String idempotencyKey);

    List<Order> findByCustomerIdOrderByCreatedAtDesc(UUID customerId);

    List<Order> findByRestaurantIdOrderByCreatedAtDesc(UUID restaurantId);

    List<Order> findByAssignedRiderIdOrderByCreatedAtDesc(UUID riderId);

    List<Order> findByAssignedRiderIdAndStatusInOrderByCreatedAtAsc(UUID riderId, List<OrderStatus> statuses);

    long countByStatus(OrderStatus status);

    long countByStatusAndAssignedRiderIdIsNull(OrderStatus status);

    long countByCreatedAtGreaterThanEqual(Instant since);

    List<Order> findByStatusInOrderByCreatedAtDesc(List<OrderStatus> statuses);

    List<Order> findAllByOrderByCreatedAtDesc();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :orderId")
    Optional<Order> findByIdForUpdate(@Param("orderId") UUID orderId);

    /**
     * Atomic assignment guard: only assigns a rider if the order is READY and still unassigned.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Order o
               SET o.assignedRiderId = :riderId,
                   o.updatedAt = :now
             WHERE o.id = :orderId
               AND o.status = com.tomato.live.order.entity.OrderStatus.READY
               AND o.assignedRiderId IS NULL
            """)
    int tryAssignRider(@Param("orderId") UUID orderId,
                       @Param("riderId") UUID riderId,
                       @Param("now") Instant now);
}
