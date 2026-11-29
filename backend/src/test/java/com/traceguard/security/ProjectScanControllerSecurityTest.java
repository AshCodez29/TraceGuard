package com.traceguard.security;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.traceguard.projects.ProjectController;
import com.traceguard.projects.ProjectService;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = ProjectController.class)
@Import({SecurityConfiguration.class, SecurityTestBeans.class})
class ProjectScanControllerSecurityTest {
    @Autowired MockMvc mockMvc;
    @MockitoBean ProjectService projectService;

    @Test
    void scanEndpointRequiresBearerAuthentication() throws Exception {
        mockMvc.perform(post("/api/projects/20/scans").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void authenticatedRequestUsesPrincipalForProjectAuthorization() throws Exception {
        when(projectService.scan(anyLong(), anyString())).thenReturn(Map.of("scan_id", 51, "status", "COMPLETED"));

        mockMvc.perform(post("/api/projects/20/scans")
                        .header("Authorization", "Bearer " + SecurityTestBeans.token("priya", "DEVELOPER"))
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isCreated());

        verify(projectService).scan(20L, "priya");
    }
}
