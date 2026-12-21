package com.tomato.live.rider.controller;

import com.tomato.live.common.exception.ApiException;
import com.tomato.live.dispatch.entity.DeliveryOffer;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.repository.DeliveryOfferRepository;
import com.tomato.live.dispatch.service.DispatchService;
import com.tomato.live.location.service.RiderLocationService;
import com.tomato.live.rider.entity.Rider;
import com.tomato.live.rider.repository.RiderRepository;
import com.tomato.live.security.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders & Offers", description = "Rider GPS location pings, pending offers, and atomic offer acceptance")
public class RiderController {

    private final RiderRepository riderRepository;
    private final RiderLocationService locationService;
    private final DeliveryOfferRepository offerRepository;
    private final DispatchService dispatchService;

    public RiderController(RiderRepository riderRepository,
                           RiderLocationService locationService,
                           DeliveryOfferRepository offerRepository,
                           DispatchService dispatchService) {
        this.riderRepository = riderRepository;
        this.locationService = locationService;
        this.offerRepository = offerRepository;
        this.dispatchService = dispatchService;
    }

    @PostMapping("/{id}/location")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    @Operation(summary = "Update rider GPS coordinates in Redis GEO and notify SSE trackers")
    public ResponseEntity<Map<String, Object>> updateLocation(
            @PathVariable UUID id,
            @Valid @RequestBody LocationRequest request,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        return ResponseEntity.ok(locationService.recordLocation(id, request.lat(), request.lng(), principal));
    }

    /**
     * Exact assignment contract:
     * { "offers": [ { "offer_id": "...", "order_id": "..." } ] }
     */
    @GetMapping("/{id}/offers")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    @Operation(summary = "List active unexpired delivery offers for a rider")
    public ResponseEntity<OffersResponse> getOffers(
            @PathVariable UUID id,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        Rider rider = riderRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found"));
        if (!principal.role().name().equals("ADMIN") && !rider.getUserId().equals(principal.userId())) {
            throw ApiException.forbidden("RIDER_OWNERSHIP_DENIED", "You can only view your own delivery offers");
        }
        List<DeliveryOffer> active = offerRepository
                .findByRiderIdAndStatusAndExpiresAtAfterOrderByOfferedAtAsc(id, OfferStatus.PENDING, Instant.now());
        List<OfferSummary> items = active.stream()
                .map(o -> new OfferSummary(o.getId().toString(), o.getOrderId().toString()))
                .toList();
        return ResponseEntity.ok(new OffersResponse(items));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @PreAuthorize("hasRole('RIDER')")
    @Operation(summary = "Atomically accept a delivery offer (enforces TTL, single assignment, and rider capacity)")
    public ResponseEntity<Map<String, Object>> acceptOffer(
            @PathVariable UUID id,
            @PathVariable UUID offerId,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        Rider rider = riderRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found"));
        if (!rider.getUserId().equals(principal.userId())) {
            throw ApiException.forbidden("RIDER_OWNERSHIP_DENIED", "You can only accept offers assigned to you");
        }
        return ResponseEntity.ok(dispatchService.acceptOffer(id, offerId));
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Admin monitoring list of riders")
    public ResponseEntity<List<Rider>> listRiders() {
        return ResponseEntity.ok(riderRepository.findAll());
    }

    public record LocationRequest(
            @NotNull(message = "lat is required")
            @DecimalMin(value = "-90.0", message = "lat must be >= -90")
            @DecimalMax(value = "90.0", message = "lat must be <= 90")
            Double lat,

            @NotNull(message = "lng is required")
            @DecimalMin(value = "-180.0", message = "lng must be >= -180")
            @DecimalMax(value = "180.0", message = "lng must be <= 180")
            Double lng
    ) {}

    public record OffersResponse(List<OfferSummary> offers) {}
    public record OfferSummary(String offer_id, String order_id) {}
}
