package com.tomato.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.dispatch.entity.DeliveryOffer;
import com.tomato.live.dispatch.repository.DeliveryOfferRepository;
import com.tomato.live.dispatch.service.DispatchService;
import com.tomato.live.location.service.RiderLocationStore;
import com.tomato.live.payment.service.PaymentWebhookService;
import com.tomato.live.restaurant.entity.MenuItem;
import com.tomato.live.restaurant.repository.MenuItemRepository;
import com.tomato.live.rider.repository.RiderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestRedisAdapters.class)
class TomatoLiveIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private MenuItemRepository menuItemRepository;
    @Autowired private PaymentWebhookService webhookService;
    @Autowired private DispatchService dispatchService;
    @Autowired private DeliveryOfferRepository offerRepository;
    @Autowired private RiderLocationStore locationStore;
    @Autowired private RiderRepository riderRepository;
    @Autowired private TestRedisAdapters.InMemoryRiderLocationStore inMemoryLocationStore;
    @Autowired private TestRedisAdapters.InMemoryDispatchStreamPublisher streamPublisher;
    @Autowired private org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    @BeforeEach
    void resetRedisTestDoubles() {
        inMemoryLocationStore.clear();
        streamPublisher.clear();
    }

    @Test
    @DisplayName("M1: Register, valid login, invalid login, unauthorized access, and role restriction")
    void authAndRbacFlow() throws Exception {
        String email = "alice-" + UUID.randomUUID().toString().substring(0, 8) + "@tomato.live";
        String registerBody = objectMapper.writeValueAsString(Map.of(
                "email", email,
                "password", "StrongPass!9",
                "fullName", "Alice Verma",
                "role", "CUSTOMER"
        ));

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andExpect(jsonPath("$.role").value("CUSTOMER"));

        // Valid login
        MvcResult loginRes = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", email, "password", "StrongPass!9"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andReturn();
        String customerToken = objectMapper.readTree(loginRes.getResponse().getContentAsString()).get("token").asText();

        // Invalid login
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", email, "password", "WrongPass"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("INVALID_CREDENTIALS"));

        // Unauthorized access to protected endpoint
        mockMvc.perform(get("/api/orders"))
                .andExpect(status().isUnauthorized());

        // Role restriction: CUSTOMER cannot access ADMIN ops dashboard
        mockMvc.perform(get("/api/ops/dashboard")
                        .header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Eval Hook + M2 + M6: Exact actor contract, order idempotency, payment gate, HMAC webhook security")
    void orderIdempotencyPaymentWebhookAndStateMachine() throws Exception {
        JsonNode actors = provisionActors(3, 1, 2, 2);
        assertThat(actors.get("riders")).hasSize(3);
        assertThat(actors.get("riders").get(0).has("id")).isTrue();
        assertThat(actors.get("riders").get(0).has("token")).isTrue();
        assertThat(actors.get("riders").get(0).get("capacity").asInt()).isEqualTo(2);
        assertThat(actors.get("restaurants")).hasSize(1);
        assertThat(actors.get("customers")).hasSize(2);

        String restId = actors.get("restaurants").get(0).get("id").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String custToken = actors.get("customers").get(0).get("token").asText();
        String otherCustToken = actors.get("customers").get(1).get("token").asText();

        List<MenuItem> menu = menuItemRepository.findByRestaurantIdAndAvailableTrueOrderByNameAsc(UUID.fromString(restId));
        assertThat(menu).isNotEmpty();
        String itemId = menu.get(0).getId().toString();

        // Client attempts to spoof total: 1.00 — server MUST compute 250.00!
        String orderPayload = """
                {
                  "restaurantId": "%s",
                  "total": 1.00,
                  "items": [ { "menuItemId": "%s", "quantity": 1 } ]
                }
                """.formatted(restId, itemId);

        String idemKey = "idem-" + UUID.randomUUID();
        MvcResult firstOrder = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(250.00))
                .andReturn();
        String orderId = objectMapper.readTree(firstOrder.getResponse().getContentAsString()).get("id").asText();

        // Duplicate idempotency key returns EXACT original order ID & total
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(orderId))
                .andExpect(jsonPath("$.total").value(250.00));

        // Another customer CANNOT read this order
        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + otherCustToken))
                .andExpect(status().isForbidden());

        // Cannot transition to ACCEPTED before verified payment
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PAYMENT_NOT_VERIFIED"));

        // Invalid signature rejected
        long nowTs = Instant.now().getEpochSecond();
        String validWebhookBody = """
                {"id":"evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":250.00}}
                """.formatted(UUID.randomUUID().toString().substring(0, 8), orderId).trim();

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + nowTs + ",v1=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validWebhookBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.errorCode").value("INVALID_SIGNATURE"));

        // Stale timestamp rejected
        long staleTs = nowTs - 600;
        String staleSig = webhookService.computeSignature(staleTs, validWebhookBody);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + staleTs + ",v1=" + staleSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validWebhookBody))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.errorCode").value("STALE_WEBHOOK"));

        // Wrong payment amount rejected
        String wrongAmtBody = """
                {"id":"evt_amt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":99.00}}
                """.formatted(UUID.randomUUID().toString().substring(0, 8), orderId).trim();
        String wrongAmtSig = webhookService.computeSignature(nowTs, wrongAmtBody);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + nowTs + ",v1=" + wrongAmtSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(wrongAmtBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("AMOUNT_MISMATCH"));

        // Valid signed webhook accepted
        String goodSig = webhookService.computeSignature(nowTs, validWebhookBody);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + nowTs + ",v1=" + goodSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validWebhookBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payment_status").value("SUCCEEDED"));

        // Replay of the exact same event_id rejected
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + nowTs + ",v1=" + goodSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validWebhookBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("WEBHOOK_REPLAY"));

        // Illegal state transition PLACED -> READY (skipping ACCEPTED) rejected
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("INVALID_STATE_TRANSITION"));

        // Now PLACED -> ACCEPTED -> READY succeeds and publishes dispatch event!
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));

        assertThat(streamPublisher.getPublishedOrderIds()).contains(UUID.fromString(orderId));
    }

    @Test
    @DisplayName("M3 + M4 + M5 + M7: Nearest rider dispatch, offline exclusion, offer expiry/late accept, SSE auth, AI support")
    void dispatchTrackingAndSupportFlow() throws Exception {
        JsonNode actors = provisionActors(3, 1, 2, 1);
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String custToken = actors.get("customers").get(0).get("token").asText();
        String otherCustToken = actors.get("customers").get(1).get("token").asText();

        String nearRiderId = actors.get("riders").get(0).get("id").asText();
        String nearRiderToken = actors.get("riders").get(0).get("token").asText();
        String secondRiderId = actors.get("riders").get(1).get("id").asText();
        String secondRiderToken = actors.get("riders").get(1).get("token").asText();
        String offlineRiderId = actors.get("riders").get(2).get("id").asText();

        // Update locations: offline rider stale (> 60s), near rider closest, second rider slightly farther
        locationStore.updateLocation(UUID.fromString(offlineRiderId), 28.6139, 77.2090, Instant.now().minusSeconds(120));
        locationStore.updateLocation(UUID.fromString(nearRiderId), 28.6140, 77.2091, Instant.now());
        locationStore.updateLocation(UUID.fromString(secondRiderId), 28.6200, 77.2150, Instant.now());

        // Rider cannot update another rider's location
        mockMvc.perform(post("/api/riders/" + secondRiderId + "/location")
                        .header("Authorization", "Bearer " + nearRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":28.614,\"lng\":77.209}"))
                .andExpect(status().isForbidden());

        String orderId = createPaidReadyOrder(restId, restToken, custToken);

        // Dispatch picks nearest ONLINE rider (excludes stale rider!)
        DeliveryOffer offer = dispatchService.dispatchOrder(UUID.fromString(orderId)).orElseThrow();
        assertThat(offer.getRiderId().toString()).isEqualTo(nearRiderId);

        // Verify exact GET /api/riders/{id}/offers contract
        mockMvc.perform(get("/api/riders/" + nearRiderId + "/offers")
                        .header("Authorization", "Bearer " + nearRiderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers[0].offer_id").value(offer.getId().toString()))
                .andExpect(jsonPath("$.offers[0].order_id").value(orderId));

        // Force expire offer inside a transaction and verify late acceptance is rejected with 410 GONE, then next rider gets offered!
        transactionTemplate.executeWithoutResult(tx -> offerRepository.markExpired(offer.getId(), Instant.now()));
        mockMvc.perform(post("/api/riders/" + nearRiderId + "/offers/" + offer.getId() + "/accept")
                        .header("Authorization", "Bearer " + nearRiderToken))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.errorCode").value("OFFER_EXPIRED"));

        DeliveryOffer retryOffer = dispatchService.dispatchOrder(UUID.fromString(orderId)).orElseThrow();
        assertThat(retryOffer.getRiderId().toString()).isEqualTo(secondRiderId);

        // Second rider accepts successfully
        mockMvc.perform(post("/api/riders/" + secondRiderId + "/offers/" + retryOffer.getId() + "/accept")
                        .header("Authorization", "Bearer " + secondRiderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ASSIGNED"));

        // Duplicate acceptance rejected
        mockMvc.perform(post("/api/riders/" + secondRiderId + "/offers/" + retryOffer.getId() + "/accept")
                        .header("Authorization", "Bearer " + secondRiderToken))
                .andExpect(status().isConflict());

        // Rider location ping updates live tracking
        mockMvc.perform(post("/api/riders/" + secondRiderId + "/location")
                        .header("Authorization", "Bearer " + secondRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":28.618,\"lng\":77.212}"))
                .andExpect(status().isOk());

        // SSE auth: another customer forbidden
        mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .header("Authorization", "Bearer " + otherCustToken))
                .andExpect(status().isForbidden());

        // M7 AI Support: authorized customer receives grounded DB answer (deterministic fallback without API key)
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "orderId", orderId,
                                "question", "Where is my order?"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("deterministic-db-fallback"))
                .andExpect(jsonPath("$.data.order.status").value("READY"))
                .andExpect(jsonPath("$.data.riderLocation.available").value(true));

        // AI Support: unauthorized customer rejected
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + otherCustToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "orderId", orderId,
                                "question", "Where is my order?"
                        ))))
                .andExpect(status().isForbidden());

        // Unknown order returns 404
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "orderId", UUID.randomUUID().toString(),
                                "question", "Where is my order?"
                        ))))
                .andExpect(status().isNotFound());
    }

    private JsonNode provisionActors(int riders, int restaurants, int customers, int capacity) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "riders", riders,
                "restaurants", restaurants,
                "customers", customers,
                "near", Map.of("lat", 28.6139, "lng", 77.2090),
                "rider_capacity", capacity
        ));
        MvcResult res = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private String createPaidReadyOrder(String restId, String restToken, String custToken) throws Exception {
        MenuItem item = menuItemRepository.findByRestaurantIdAndAvailableTrueOrderByNameAsc(UUID.fromString(restId)).get(0);
        String payload = objectMapper.writeValueAsString(Map.of(
                "restaurantId", restId,
                "items", List.of(Map.of("menuItemId", item.getId().toString(), "quantity", 1))
        ));
        MvcResult orderRes = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", "k-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(orderRes.getResponse().getContentAsString()).get("id").asText();

        long ts = Instant.now().getEpochSecond();
        String whBody = """
                {"id":"evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":250.00}}
                """.formatted(UUID.randomUUID(), orderId).trim();
        String sig = webhookService.computeSignature(ts, whBody);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + ts + ",v1=" + sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(whBody))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk());

        return orderId;
    }
}
