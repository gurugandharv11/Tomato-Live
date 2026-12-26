package com.tomato.live;

import com.tomato.live.auth.entity.Role;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.security.JwtService;
import com.tomato.live.support.service.AiSupportService;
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
class AiGroundingAndGreetingTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JwtService jwtService;
    @Autowired private AiSupportService aiSupportService;

    private String mintAdminToken() {
        String email = "ai-admin-" + UUID.randomUUID().toString().substring(0, 8) + "@tomato.test";
        User u = userRepository.save(new User(UUID.randomUUID(), email, passwordEncoder.encode("Pass!123"), "Admin", Role.ADMIN));
        return jwtService.generateToken(u.getId(), u.getEmail(), Role.ADMIN, u.getId());
    }

    @Test
    @DisplayName("Greeting matcher responds naturally to English and Hinglish greetings without DB queries")
    void matchesConversationalGreetings() {
        assertThat(AiSupportService.matchGreeting("Hi")).contains("Welcome to Tomato Live");
        assertThat(AiSupportService.matchGreeting("hello!")).contains("Welcome to Tomato Live");
        assertThat(AiSupportService.matchGreeting("Kaise ho?")).contains("Main badhiya hoon");
        assertThat(AiSupportService.matchGreeting("Where is my order?")).isNull();
        assertThat(AiSupportService.matchGreeting("Why is my order delayed?")).isNull();
    }

    @Test
    @DisplayName("Ops assistant returns natural greeting (not DB snapshot) for Hi and Kaise ho")
    void opsAssistantRoutesGreetings() throws Exception {
        String adminToken = mintAdminToken();
        mockMvc.perform(post("/api/ops/assistant")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Hi\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("greeting"))
                .andExpect(jsonPath("$.mode").value("greeting"))
                .andExpect(jsonPath("$.answer").value("Hello! Welcome to Tomato Live. How can I help you with orders, dispatch or delivery operations?"));

        mockMvc.perform(post("/api/ops/assistant")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Kaise ho?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("greeting"))
                .andExpect(jsonPath("$.answer").value("Main badhiya hoon! Aapko order tracking ya operations mein kya help chahiye?"));
    }

    @Test
    @DisplayName("GET /api/ops/delays/summary returns real delay classification breakdown for ADMIN")
    void delaySummaryEndpointWorks() throws Exception {
        String adminToken = mintAdminToken();
        mockMvc.perform(get("/api/ops/delays/summary")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalActiveOrders").isNumber())
                .andExpect(jsonPath("$.delayedOrdersCount").isNumber())
                .andExpect(jsonPath("$.breakdownByCategory").isMap())
                .andExpect(jsonPath("$.delayedRestaurants").isMap())
                .andExpect(jsonPath("$.items").isArray());
    }

    @Test
    @DisplayName("Grounding validator rejects LLM answers that contradict verified DB order status")
    void rejectsContradictingLlmStatus() {
        Map<String, Object> verified = Map.of("status", "PLACED");
        // Uses package-private method via reflection or direct call in test
        boolean ok = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                aiSupportService, "isGroundedAnswer", "Your order is DELIVERED right now!", verified);
        boolean valid = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                aiSupportService, "isGroundedAnswer", "Your order is PLACED and awaiting payment.", verified);

        assertThat(ok).isFalse();
        assertThat(valid).isTrue();
    }
}
