package com.seojs.aisenpai_backend.config;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebClientConfigTest {

    @Test
    void lastAllowedSuccessfulRequest_IsNotTreatedAsRateLimited() {
        ClientResponse response = ClientResponse.create(HttpStatus.OK)
                .header("X-RateLimit-Remaining", "0")
                .build();
        assertFalse(WebClientConfig.isRateLimited(response));
    }

    @Test
    void forbiddenWithNoRemainingQuota_IsRateLimited() {
        assertTrue(WebClientConfig.isRateLimited(ClientResponse.create(HttpStatus.FORBIDDEN)
                .header("X-RateLimit-Remaining", "0").build()));
        assertTrue(WebClientConfig.isRateLimited(ClientResponse.create(HttpStatus.TOO_MANY_REQUESTS)
                .header("X-RateLimit-Remaining", "0").build()));
    }

    @Test
    void forbiddenWithRemainingQuota_IsNotRateLimited() {
        assertFalse(WebClientConfig.isRateLimited(ClientResponse.create(HttpStatus.FORBIDDEN)
                .header("X-RateLimit-Remaining", "42").build()));
        assertFalse(WebClientConfig.isRateLimited(ClientResponse.create(HttpStatus.FORBIDDEN).build()));
    }
}
