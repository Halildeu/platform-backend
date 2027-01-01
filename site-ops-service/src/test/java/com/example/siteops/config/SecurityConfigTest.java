package com.example.siteops.config;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SecurityConfigTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void healthIsReachableWithoutCredentials() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    void theWebhookIsClosedWhileTheChannelIsOff() throws Exception {
        // Reachable through the filter chain, but with no key configured it
        // lets nothing in, signed or not.
        mvc.perform(post("/internal/channel/waha/webhook")
                        .contentType("application/json").content("{\"event\":\"message\"}")
                        .header("X-Webhook-Hmac", "00").header("X-Webhook-Hmac-Algorithm", "sha512"))
                .andExpect(status().isServiceUnavailable());
        mvc.perform(get("/internal/channel/waha/webhook")).andExpect(status().isForbidden());
    }

    @Test
    void everyOtherPathIsRefused() throws Exception {
        mvc.perform(get("/api/v1/site-ops/tasks")).andExpect(status().isForbidden());
        mvc.perform(post("/internal/anything")).andExpect(status().isForbidden());
        mvc.perform(get("/actuator/env")).andExpect(status().isForbidden());
    }
}
