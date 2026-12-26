package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestRedisAdapters.class)
class AuthRegistrationSecurityTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository userRepository;

    @Test
    @DisplayName("Public registration allows CUSTOMER, RESTAURANT, and RIDER")
    void allowsStandardPublicRoles() throws Exception {
        for (String role : new String[]{"CUSTOMER", "RESTAURANT", "RIDER"}) {
            String email = role.toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 8) + "@tomato.test";
            mockMvc.perform(post("/api/auth/register")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "email", email,
                                    "password", "StrongPass!123",
                                    "fullName", "Test " + role,
                                    "role", role
                            ))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.role").value(role))
                    .andExpect(jsonPath("$.token").isNotEmpty());
        }
    }

    @Test
    @DisplayName("Public registration rejects ADMIN role with HTTP 403 and does not persist user")
    void rejectsAdminPublicRegistration() throws Exception {
        String email = "attacker-admin-" + UUID.randomUUID().toString().substring(0, 8) + "@tomato.test";
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", email,
                                "password", "StrongPass!123",
                                "fullName", "Unauthorized Admin",
                                "role", "ADMIN"
                        ))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("PRIVILEGED_ROLE_FORBIDDEN"));

        assertThat(userRepository.existsByEmailIgnoreCase(email)).isFalse();
    }
}
