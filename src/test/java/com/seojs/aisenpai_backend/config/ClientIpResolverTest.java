package com.seojs.aisenpai_backend.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ClientIpResolverTest {

    @Test
    void usesProxySetRealIpAndIgnoresClientControlledForwardedFor() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.2");
        request.addHeader("X-Forwarded-For", "1.2.3.4, 203.0.113.7"); // 첫 값은 클라이언트가 위조 가능
        request.addHeader("X-Real-IP", "203.0.113.7");

        assertEquals("203.0.113.7", ClientIpResolver.resolve(request));
    }

    @Test
    void fallsBackToRemoteAddrAndCapsLength() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.2");
        request.addHeader("X-Forwarded-For", "1.2.3.4");
        assertEquals("10.0.0.2", ClientIpResolver.resolve(request));

        MockHttpServletRequest longHeader = new MockHttpServletRequest();
        longHeader.addHeader("X-Real-IP", "x".repeat(100));
        assertEquals(45, ClientIpResolver.resolve(longHeader).length());
    }
}
