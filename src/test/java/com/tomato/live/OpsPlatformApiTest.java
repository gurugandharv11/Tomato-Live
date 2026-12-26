package com.tomato.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.restaurant.entity.MenuItem;
import com.tomato.live.restaurant.repository.MenuItemRepository;
import com.tomato.live.security.JwtService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestRedisAdapters.class)
class OpsPlatformApiTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private MenuItemRepository menuItemRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JwtService jwtService;

    @Test
    @DisplayName("Ops Platform APIs enforce ADMIN RBAC and return real DB telemetry")
    void opsEndpointsEnforceRbacAndReturnLiveData() throws Exception {
        // Provision an ADMIN through authorized internal repository (public ADMIN registration is blocked with 403)
        String adminEmail = "ops-admin-" + UUID.randomUUID().toString().substring(0, 8) + "@tomato.live";
        UUID adminId = UUID.randomUUID();
        User admin = userRepository.save(new User(adminId, adminEmail, passwordEncoder.encode("AdminPass!123"), "Ops Lead", Role.ADMIN));
        String adminToken = jwtService.generateToken(admin.getId(), admin.getEmail(), Role.ADMIN, admin.getId());

        // Provision real actors + place an order
        MvcResult actorsRes = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "riders", 2,
                                "restaurants", 1,
                                "customers", 1,
                                "near", Map.of("lat", 28.6139, "lng", 77.2090),
                                "rider_capacity", 2
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode actors = objectMapper.readTree(actorsRes.getResponse().getContentAsString());
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String custToken = actors.get("customers").get(0).get("token").asText();

        // CUSTOMER must be rejected from all /api/ops/** endpoints
        mockMvc.perform(get("/api/ops/orders").header("Authorization", "Bearer " + custToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ops/riders").header("Authorization", "Bearer " + custToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ops/map").header("Authorization", "Bearer " + custToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ops/dispatch").header("Authorization", "Bearer " + custToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/ops/system-health").header("Authorization", "Bearer " + custToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/ops/assistant")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Summarize dispatch performance\"}"))
                .andExpect(status().isForbidden());

        // Create a real order as customer
        MenuItem item = menuItemRepository.findByRestaurantIdAndAvailableTrueOrderByNameAsc(UUID.fromString(restId)).get(0);
        MvcResult orderRes = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", "ops-test-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "restaurantId", restId,
                                "items", List.of(Map.of("menuItemId", item.getId().toString(), "quantity", 1))
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(orderRes.getResponse().getContentAsString()).get("id").asText();

        // Verify all ADMIN ops endpoints return live DB records
        mockMvc.perform(get("/api/ops/dashboard").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalOrders").isNumber())
                .andExpect(jsonPath("$.totalOrdersToday").isNumber())
                .andExpect(jsonPath("$.availableRiders").isNumber())
                .andExpect(jsonPath("$.ordersByStatus.PLACED").isNumber());

        mockMvc.perform(get("/api/ops/orders?page=0&size=10&q=" + orderId)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(orderId))
                .andExpect(jsonPath("$.total").value(1));

        mockMvc.perform(get("/api/ops/orders/" + orderId + "/timeline")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order.id").value(orderId))
                .andExpect(jsonPath("$.timeline[0].toStatus").value("PLACED"));

        mockMvc.perform(get("/api/ops/riders").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").isNotEmpty())
                .andExpect(jsonPath("$[0].capacity").isNumber());

        mockMvc.perform(get("/api/ops/map").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.restaurants").isArray())
                .andExpect(jsonPath("$.riders").isArray())
                .andExpect(jsonPath("$.activeDeliveries").isArray());

        mockMvc.perform(get("/api/ops/dispatch").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary").isMap())
                .andExpect(jsonPath("$.offers").isArray())
                .andExpect(jsonPath("$.assignments").isArray())
                .andExpect(jsonPath("$.dispatchEvents").isArray());

        mockMvc.perform(get("/api/ops/system-health").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.database.status").value("UP"))
                .andExpect(jsonPath("$.sse.activeSubscribers").isNumber());

        mockMvc.perform(get("/api/ops/notifications").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/ops/assistant")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Which orders are delayed?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").isNotEmpty())
                .andExpect(jsonPath("$.source").value("deterministic-db-fallback"));
    }
}
