package com.tomato.live.dispatch.repository;

import com.tomato.live.dispatch.entity.DeliveryOffer;
import com.tomato.live.dispatch.entity.OfferStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DeliveryOfferRepository extends JpaRepository<DeliveryOffer, UUID> {

    List<DeliveryOffer> findByRiderIdAndStatusAndExpiresAtAfterOrderByOfferedAtAsc(UUID riderId, OfferStatus status, Instant now);

    List<DeliveryOffer> findByOrderId(UUID orderId);

    Optional<DeliveryOffer> findByIdAndRiderId(UUID id, UUID riderId);

    Optional<DeliveryOffer> findFirstByOrderIdAndStatus(UUID orderId, OfferStatus status);

    List<DeliveryOffer> findByStatusAndExpiresAtLessThanEqual(OfferStatus status, Instant now);

    long countByStatus(OfferStatus status);
    long countByRiderIdAndStatusAndExpiresAtAfter(UUID riderId, OfferStatus status, Instant now);
    List<DeliveryOffer> findTop100ByOrderByOfferedAtDesc();
    List<DeliveryOffer> findTop100ByStatusOrderByOfferedAtDesc(OfferStatus status);

    /**
     * Atomic state transition: PENDING -> ACCEPTED only if not expired.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE DeliveryOffer o
               SET o.status = com.tomato.live.dispatch.entity.OfferStatus.ACCEPTED,
                   o.respondedAt = :now,
                   o.updatedAt = :now
             WHERE o.id = :offerId
               AND o.riderId = :riderId
               AND o.status = com.tomato.live.dispatch.entity.OfferStatus.PENDING
               AND o.expiresAt > :now
            """)
    int tryAcceptOffer(@Param("offerId") UUID offerId,
                       @Param("riderId") UUID riderId,
                       @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE DeliveryOffer o
               SET o.status = com.tomato.live.dispatch.entity.OfferStatus.EXPIRED,
                   o.respondedAt = :now,
                   o.updatedAt = :now
             WHERE o.id = :offerId
               AND o.status = com.tomato.live.dispatch.entity.OfferStatus.PENDING
            """)
    int markExpired(@Param("offerId") UUID offerId, @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE DeliveryOffer o
               SET o.status = com.tomato.live.dispatch.entity.OfferStatus.CANCELLED,
                   o.respondedAt = :now,
                   o.updatedAt = :now
             WHERE o.orderId = :orderId
               AND o.status = com.tomato.live.dispatch.entity.OfferStatus.PENDING
               AND o.id <> :acceptedOfferId
            """)
    int cancelOtherPendingOffers(@Param("orderId") UUID orderId,
                                 @Param("acceptedOfferId") UUID acceptedOfferId,
                                 @Param("now") Instant now);
}
