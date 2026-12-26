package com.tomato.live.dispatch.repository;

import com.tomato.live.dispatch.entity.DispatchEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface DispatchEventRepository extends JpaRepository<DispatchEvent, UUID> {
    List<DispatchEvent> findTop50ByOrderIdOrderByCreatedAtDesc(UUID orderId);
    long countByStatus(String status);
    List<DispatchEvent> findTop100ByOrderByCreatedAtDesc();
    List<DispatchEvent> findTop50ByStatusInOrderByCreatedAtDesc(List<String> statuses);
}
