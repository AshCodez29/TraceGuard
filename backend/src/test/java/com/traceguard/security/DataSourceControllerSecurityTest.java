package com.traceguard.security;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.traceguard.datasource.DataSourceApiAdvice;
import com.traceguard.datasource.DataSourceConnectionService;
import com.traceguard.datasource.DataSourceController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

@WebMvcTest(controllers = DataSourceController.class)
@Import({SecurityConfiguration.class, SecurityTestBeans.class})
class DataSourceControllerSecurityTest {
    @Autowired MockMvc mockMvc;
    @MockitoBean DataSourceConnectionService service;

    @Test
    void requiresExistingBearerAuthentication() throws Exception {
        mockMvc.perform(post("/api/data-sources/validate").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsOversizedBodyAndReturnsSanitizedErrorContract() throws Exception {
        String body = "{\"unknown\":\"" + "x".repeat(DataSourceApiAdvice.MAX_BODY_BYTES + 10) + "\"}";
        mockMvc.perform(post("/api/data-sources/validate")
                        .header("Authorization", "Bearer " + SecurityTestBeans.token("priya", "DEVELOPER"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.error").value("request_too_large"))
                .andExpect(jsonPath("$.message").value("Connection validation request is too large"))
                .andExpect(jsonPath("$.trace").doesNotExist());
    }

    @Test
    void mapsDisallowedDestinationToConsistentSafeError() throws Exception {
        when(service.validate(any())).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN,
                "Target destination is not allowed"));
        mockMvc.perform(post("/api/data-sources/validate")
                        .header("Authorization", "Bearer " + SecurityTestBeans.token("priya", "DEVELOPER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"engine\":\"mysql\",\"host\":\"db.test\",\"port\":3306,\"database\":\"db\",\"username\":\"reader\",\"password\":\"secret\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("request_rejected"))
                .andExpect(jsonPath("$.message").value("Target destination is not allowed"))
                .andExpect(jsonPath("$.password").doesNotExist())
                .andExpect(jsonPath("$.trace").doesNotExist());
    }

    @Test
    void validationAndConnectionErrorsUseSafeHttpErrorShape() throws Exception {
        String validRequest = "{\"engine\":\"mysql\",\"host\":\"db.test\",\"port\":3306,\"database\":\"db\",\"username\":\"reader\",\"password\":\"secret\"}";
        String token = "Bearer " + SecurityTestBeans.token("priya", "DEVELOPER");
        mockMvc.perform(post("/api/data-sources/validate").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"engine\":\"postgres\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request"))
                .andExpect(jsonPath("$.password").doesNotExist());

        org.mockito.Mockito.doThrow(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Target validation timed out"))
                .when(service).validate(any());
        mockMvc.perform(post("/api/data-sources/validate").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(validRequest))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.error").value("target_connection_failed"))
                .andExpect(jsonPath("$.message").value("Target validation timed out"))
                .andExpect(jsonPath("$.password").doesNotExist());

        org.mockito.Mockito.doThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "Could not connect to the target database")).when(service).validate(any());
        mockMvc.perform(post("/api/data-sources/validate").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(validRequest))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("target_connection_failed"))
                .andExpect(jsonPath("$.password").doesNotExist());
    }
}
