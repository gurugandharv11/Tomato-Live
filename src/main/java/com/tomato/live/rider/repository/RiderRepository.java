package com.tomato.live.rider.repository;

import com.tomato.live.rider.entity.Rider;
import com.tomato.live.rider.entity.RiderStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RiderRepository extends JpaRepository<Rider, UUID> {

    Optional<Rider> findByUserId(UUID userId);

    List<Rider> findByStatusIn(List<RiderStatus> statuses);

    long countByStatusIn(List<RiderStatus> statuses);

    /**
     * Atomic conditional reservation of rider capacity.
     * Returns 1 iff rider exists, is not OFFLINE, and active_orders < capacity.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Rider r
               SET r.activeOrders = r.activeOrders + 1,
                   r.status = CASE WHEN (r.activeOrders + 1) >= r.capacity THEN com.tomato.live.rider.entity.RiderStatus.BUSY ELSE com.tomato.live.rider.entity.RiderStatus.ONLINE END,
                   r.updatedAt = :now
             WHERE r.id = :riderId
               AND r.activeOrders < r.capacity
               AND r.status <> com.tomato.live.rider.entity.RiderStatus.OFFLINE
            """)
    int tryReserveCapacity(@Param("riderId") UUID riderId, @Param("now") Instant now);

    /**
     * Atomic release of rider capacity when an order is delivered or cancelled.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Rider r
               SET r.activeOrders = CASE WHEN r.activeOrders > 0 THEN r.activeOrders - 1 ELSE 0 END,
                   r.status = CASE WHEN r.status = com.tomato.live.rider.entity.RiderStatus.OFFLINE THEN com.tomato.live.rider.entity.RiderStatus.OFFLINE ELSE com.tomato.live.rider.entity.RiderStatus.ONLINE END,
                   r.updatedAt = :now
             WHERE r.id = :riderId
            """)
    int releaseCapacity(@Param("riderId") UUID riderId, @Param("now") Instant now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Rider r
               SET r.status = CASE WHEN r.activeOrders >= r.capacity THEN com.tomato.live.rider.entity.RiderStatus.BUSY ELSE com.tomato.live.rider.entity.RiderStatus.ONLINE END,
                   r.lastLat = :lat,
                   r.lastLng = :lng,
                   r.lastSeenAt = :seenAt,
                   r.updatedAt = :seenAt
             WHERE r.id = :riderId
            """)
    int markOnlineWithSnapshot(@Param("riderId") UUID riderId,
                               @Param("lat") double lat,
                               @Param("lng") double lng,
                               @Param("seenAt") Instant seenAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE Rider r
               SET r.status = com.tomato.live.rider.entity.RiderStatus.OFFLINE,
                   r.updatedAt = :now
             WHERE r.id = :riderId
               AND r.status <> com.tomato.live.rider.entity.RiderStatus.OFFLINE
            """)
    int markOffline(@Param("riderId") UUID riderId, @Param("now") Instant now);
}
