package com.seojs.aisenpai_backend.exception;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ExceptionRestControllerAdviceTest {

    private MockMvc mockMvc;

    @RestController
    static class ThrowingController {
        @GetMapping("/throw")
        void throwIt(@RequestParam String type) {
            switch (type) {
                case "security" -> throw new SecurityException("Repository admin permission is required.");
                case "login" -> throw new InvalidGithubTokenException("GitHub login is required.");
                case "github404" -> throw new GitHubApiEx("Failed to get repository (Body: secret-internal-body)",
                        WebClientResponseException.create(404, "Not Found", HttpHeaders.EMPTY,
                                "secret-internal-body".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
                case "github500" -> throw new GitHubApiEx("boom secret-internal-body",
                        WebClientResponseException.create(500, "Server Error", HttpHeaders.EMPTY, new byte[0], null));
                case "npe" -> throw new NullPointerException("secret-internal-detail");
                case "ratelimit" -> throw new GitHubApiEx("Failed to get repository",
                        new GithubRateLimitEx("GitHub API rate limit exceeded."));
                case "base64" -> throw new IllegalArgumentException("Illegal base64 character secret-internal-detail");
                case "illegal" -> throw new IllegalArgumentException("Notification not found: 1");
                default -> { }
            }
        }

        @PostMapping("/body")
        void body(@RequestBody Map<String, String> body) {
        }

        @GetMapping("/typed/{id}")
        void typed(@org.springframework.web.bind.annotation.PathVariable Long id) {
        }
    }

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new ThrowingController())
                .setControllerAdvice(new ExceptionRestControllerAdvice())
                .build();
    }

    @Test
    void permissionDenied_Returns403NotUnauthorized() throws Exception {
        mockMvc.perform(get("/throw").param("type", "security"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SECURITY_VIOLATION"));
    }

    @Test
    void missingLogin_Returns401() throws Exception {
        mockMvc.perform(get("/throw").param("type", "login"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_GITHUB_TOKEN"));
    }

    @Test
    void githubNotFound_MapsStatusAndHidesResponseBody() throws Exception {
        mockMvc.perform(get("/throw").param("type", "github404"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("GITHUB_API_ERROR"))
                .andExpect(content().string(not(containsString("secret-internal-body"))));
        mockMvc.perform(get("/throw").param("type", "github500"))
                .andExpect(status().isBadGateway())
                .andExpect(content().string(not(containsString("secret-internal-body"))));
    }

    @Test
    void wrappedGithubRateLimit_Returns429() throws Exception {
        mockMvc.perform(get("/throw").param("type", "ratelimit"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("GITHUB_RATE_LIMIT"));
    }

    @Test
    void illegalArgument_HidesInternalMessage() throws Exception {
        mockMvc.perform(get("/throw").param("type", "base64"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(not(containsString("secret-internal-detail"))));
    }

    @Test
    void unexpectedException_Returns500WithoutInternalDetail() throws Exception {
        mockMvc.perform(get("/throw").param("type", "npe"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("RUNTIME_EX"))
                .andExpect(content().string(not(containsString("secret-internal-detail"))));
    }

    @Test
    void clientErrors_Return400() throws Exception {
        mockMvc.perform(get("/throw").param("type", "illegal"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        // Spring MVC 표준 예외(본문 파싱 실패)는 원래 상태 코드 유지
        mockMvc.perform(post("/body").contentType("application/json").content("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        mockMvc.perform(get("/typed/abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }
}
