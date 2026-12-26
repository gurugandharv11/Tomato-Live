package com.tomato.live.dispatch.repository;

import com.tomato.live.dispatch.entity.DeliveryAssignment;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DeliveryAssignmentRepository extends JpaRepository<DeliveryAssignment, UUID> {
    Optional<DeliveryAssignment> findByOrderId(UUID orderId);
    boolean existsByOrderId(UUID orderId);
    List<DeliveryAssignment> findByRiderIdAndStatus(UUID riderId, String status);
    long countByStatus(String status);
    long countByRiderIdAndStatus(UUID riderId, String status);
    List<DeliveryAssignment> findTop100ByOrderByAssignedAtDesc();
    List<DeliveryAssignment> findByStatusOrderByAssignedAtDesc(String status);
}
