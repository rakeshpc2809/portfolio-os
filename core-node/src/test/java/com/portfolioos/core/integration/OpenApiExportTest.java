package com.portfolioos.core.integration;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OpenApiExportTest extends BaseIntegrationTest {

    @Test
    void exportOpenApiSpec() throws Exception {
        MvcResult result = mockMvc.perform(
                get("/v3/api-docs")
                    .header("X-Api-Auth-Token", AUTH_TOKEN)
            )
            .andExpect(status().isOk())
            .andReturn();

        String json = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(json.contains("\"openapi\""), "Expected valid OpenAPI JSON document");
        assertTrue(json.contains("/api/v1/sync/snapshot"), "Expected /api/v1/sync/snapshot path in OpenAPI spec");

        Path targetSpec = Path.of("target/openapi.json");
        Files.createDirectories(targetSpec.getParent());
        Files.writeString(targetSpec, json, StandardCharsets.UTF_8);

        Path webDir = Path.of("../web");
        if (Files.isDirectory(webDir)) {
            Files.writeString(webDir.resolve("openapi.json"), json, StandardCharsets.UTF_8);
        }
    }
}
