package com.yorijori.catalog;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = "INTERNAL_API_KEY=")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CatalogServiceApplicationTests {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void unconfiguredInternalKeyRejectsBatch() throws Exception {
        mockMvc.perform(post("/internal/v1/products/batch").header("X-Internal-Key", "test-only-key")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void inventoryIsNotRegisteredOutsideInventoryTest() throws Exception {
        mockMvc.perform(post("/internal/v1/inventory/operations").contentType("application/json").content("{}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void requiresLoginBeforeLookingUpProduct() throws Exception {
        mockMvc.perform(get("/api/v1/products/00042"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void duplicateGatewayIdsAreRejected() throws Exception {
        mockMvc.perform(get("/api/v1/products/00042").header("X-User-Id", "member-1", "member-2"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void unconfiguredInternalKeyDeniesCandidatesEvenWithRole() throws Exception {
        mockMvc.perform(get("/internal/v1/products/candidates").param("keyword", "abc")
                        .header("X-Internal-Key", "anything")
                        .with(request -> { request.addUserRole("COMBINATION_SERVICE"); return request; }))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void actuatorHealthReturnsUp() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }
}
