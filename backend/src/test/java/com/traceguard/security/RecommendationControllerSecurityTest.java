package com.traceguard.security;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.traceguard.ai.RecommendationService;
import com.traceguard.ai.RecommendationRunResponse;
import com.traceguard.ai.ScanRecommendationsResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = com.traceguard.ai.RecommendationController.class)
@Import({SecurityConfiguration.class, SecurityTestBeans.class})
class RecommendationControllerSecurityTest {
    @Autowired MockMvc mockMvc;
    @MockitoBean RecommendationService recommendationService;

    @Test
    void generationAndRetrievalRequireJwt() throws Exception {
        mockMvc.perform(post("/api/scans/44/recommendations")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/scans/44/recommendations")).andExpect(status().isUnauthorized());
    }

    @Test
    void authenticatedPrincipalIsPassedToBothOperations() throws Exception {
        when(recommendationService.generate(eq(44L), eq("priya"), isNull()))
                .thenReturn(new RecommendationRunResponse(8, 44, "NO_FINDINGS", "gemini-test",
                        null, null, 0, 0, null, List.of()));
        when(recommendationService.get(44L, "priya", null))
                .thenReturn(new ScanRecommendationsResponse(44, "NOT_GENERATED", null, List.of()));
        String token = "Bearer " + SecurityTestBeans.token("priya", "DEVELOPER");

        mockMvc.perform(post("/api/scans/44/recommendations").header("Authorization", token))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/scans/44/recommendations").header("Authorization", token))
                .andExpect(status().isOk());

        verify(recommendationService).generate(44L, "priya", null);
        verify(recommendationService).get(44L, "priya", null);
    }
}
