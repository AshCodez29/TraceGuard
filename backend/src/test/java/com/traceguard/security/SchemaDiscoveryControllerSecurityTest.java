package com.traceguard.security;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.traceguard.datasource.DataSourceApiAdvice;
import com.traceguard.datasource.SchemaDiscoveryController;
import com.traceguard.datasource.SchemaDiscoveryRequest;
import com.traceguard.datasource.SchemaDiscoveryResponse;
import com.traceguard.datasource.SchemaDiscoveryService;
import com.traceguard.datasource.OrphanDetectionService;
import com.traceguard.datasource.OrphanDetectionResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

@WebMvcTest(controllers = SchemaDiscoveryController.class)
@Import({SecurityConfiguration.class, SecurityTestBeans.class})
class SchemaDiscoveryControllerSecurityTest {
    @Autowired MockMvc mockMvc;
    @MockitoBean SchemaDiscoveryService discoveryService;
    @MockitoBean OrphanDetectionService orphanDetectionService;

    private String token() { return "Bearer " + SecurityTestBeans.token("priya", "DEVELOPER"); }

    @Test
    void requiresBearerAuthentication() throws Exception {
        mockMvc.perform(post("/api/data-sources/discover").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void requiresBearerAuthenticationForOrphanDetection() throws Exception {
        mockMvc.perform(post("/api/data-sources/detect-orphans").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void validatesRequestAndRejectsOversizedBody() throws Exception {
        mockMvc.perform(post("/api/data-sources/discover").header("Authorization", token())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"engine\":\"postgres\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request"))
                .andExpect(jsonPath("$.password").doesNotExist());
        String largeBody = "{\"unknown\":\"" + "x".repeat(DataSourceApiAdvice.MAX_BODY_BYTES + 1) + "\"}";
        mockMvc.perform(post("/api/data-sources/discover").header("Authorization", token())
                        .contentType(MediaType.APPLICATION_JSON).content(largeBody))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.error").value("request_too_large"));
    }

    @Test
    void returnsMetadataWithoutCredentials() throws Exception {
        SchemaDiscoveryResponse.ColumnMetadata id = new SchemaDiscoveryResponse.ColumnMetadata(
                "id", "bigint", -5, 20, 0, false, null, 1, true, false);
        SchemaDiscoveryResponse response = new SchemaDiscoveryResponse("mysql", "sales", 1,
                List.of(new SchemaDiscoveryResponse.TableMetadata("orders", "TABLE", List.of(id),
                        new SchemaDiscoveryResponse.PrimaryKeyMetadata("pk_orders", List.of("id")), List.of())), List.of());
        when(discoveryService.discover(any(SchemaDiscoveryRequest.class))).thenReturn(response);
        mockMvc.perform(post("/api/data-sources/discover").header("Authorization", token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"engine\":\"mysql\",\"host\":\"localhost\",\"port\":3306,\"database\":\"sales\",\"username\":\"reader\",\"password\":\"secret-value\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tableCount").value(1))
                .andExpect(jsonPath("$.tables[0].columns[0].name").value("id"))
                .andExpect(jsonPath("$.tables[0].primaryKey.columns[0]").value("id"))
                .andExpect(jsonPath("$.password").doesNotExist());
    }

    @Test
    void sanitizesMetadataConnectionFailure() throws Exception {
        when(discoveryService.discover(any(SchemaDiscoveryRequest.class))).thenThrow(
                new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not connect to the target database"));
        mockMvc.perform(post("/api/data-sources/discover").header("Authorization", token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"engine\":\"mysql\",\"host\":\"localhost\",\"port\":3306,\"database\":\"sales\",\"username\":\"reader\",\"password\":\"secret-value\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("target_connection_failed"))
                .andExpect(jsonPath("$.message").value("Could not connect to the target database"))
                .andExpect(jsonPath("$.password").doesNotExist())
                .andExpect(jsonPath("$.trace").doesNotExist());
    }

    @Test
    void returnsOrphanFindingsWithoutConnectionCredentials() throws Exception {
        OrphanDetectionResponse response = new OrphanDetectionResponse("mysql", "sales", 1, 0,
                List.of(new OrphanDetectionResponse.Finding("fk_orders_customer", "orders", "customer_id",
                        "sales", "customers", "id", 1, List.of("999"))), List.of());
        when(orphanDetectionService.detect(any(SchemaDiscoveryRequest.class))).thenReturn(response);
        mockMvc.perform(post("/api/data-sources/detect-orphans").header("Authorization", token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"engine\":\"mysql\",\"host\":\"localhost\",\"port\":3306,\"database\":\"sales\",\"username\":\"reader\",\"password\":\"secret-value\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.findings[0].orphanCount").value(1))
                .andExpect(jsonPath("$.findings[0].sampleValues[0]").value("999"))
                .andExpect(jsonPath("$.password").doesNotExist());
    }
}
