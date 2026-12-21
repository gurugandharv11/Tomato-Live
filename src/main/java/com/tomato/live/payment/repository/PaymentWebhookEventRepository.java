package com.tomato.live.payment.repository;

import com.tomato.live.payment.entity.PaymentWebhookEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface PaymentWebhookEventRepository extends JpaRepository<PaymentWebhookEvent, UUID> {
    boolean existsByEventId(String eventId);
    Optional<PaymentWebhookEvent> findByEventId(String eventId);
}
