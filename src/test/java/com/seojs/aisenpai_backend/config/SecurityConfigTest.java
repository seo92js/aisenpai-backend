package com.seojs.aisenpai_backend.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
class SecurityConfigTest {

    @Autowired
    private WebApplicationContext context;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void unauthenticatedApiRequest_Returns401InsteadOfOAuthRedirect() throws Exception {
        // axios 기본 Accept 헤더(text/plain 포함)로도 302가 아닌 401이어야 한다
        mockMvc.perform(get("/api/github/repositories").header("Accept", "application/json, text/plain, */*"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist("Location"));
    }

    @Test
    void sessionWithoutAuthorizedClient_Returns401() throws Exception {
        // 세션은 살아 있지만 OAuth2AuthorizedClient가 없으면 GitHubTokenValidationFilter가 인증을 해제한다
        mockMvc.perform(post("/api/pull-request/o/r/1/review")
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void anonymousPageView_IsAccepted() throws Exception {
        mockMvc.perform(post("/api/analytics/pageview")
                        .contentType("application/json")
                        .content("{\"path\":\"/\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void responses_DenyCrossOriginFraming() throws Exception {
        mockMvc.perform(get("/api/github/status"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Frame-Options", "SAMEORIGIN"));
    }

    @Test
    void crossOriginRequest_IsRejectedByCors() throws Exception {
        mockMvc.perform(post("/api/github/register?owner=a&repository=b").header("Origin", "https://evil.example"))
                .andExpect(status().isForbidden());
    }
}
