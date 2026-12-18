package com.seojs.aisenpai_backend.analytics.controller;

import com.seojs.aisenpai_backend.config.ClientIpResolver;
import com.seojs.aisenpai_backend.analytics.service.PageViewService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/analytics")
@RequiredArgsConstructor
public class AnalyticsController {

    private static final String VISITOR_COOKIE_NAME = "_vid";
    private static final int COOKIE_MAX_AGE = 60 * 60 * 24;
    private static final int MAX_COLUMN_LENGTH = 500;

    private final PageViewService pageViewService;

    @PostMapping("/pageview")
    public void recordPageView(
            @RequestBody PageViewRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {

        String sessionId = getOrCreateSessionId(httpRequest, httpResponse);
        String ipAddress = ClientIpResolver.resolve(httpRequest);
        String userAgent = httpRequest.getHeader("User-Agent");

        // 비로그인 공개 엔드포인트이므로 컬럼 길이(500)를 넘는 값은 잘라서 저장 (초과 시 비동기 저장이 조용히 실패함)
        pageViewService.recordPageView(sessionId, truncate(request.path(), MAX_COLUMN_LENGTH), ipAddress,
                truncate(userAgent, MAX_COLUMN_LENGTH));
    }

    /** 직접 발급한 UUID 형식만 인정한다 (임의 길이의 쿠키 값이 저장되지 않도록) */
    private static boolean isValidVisitorId(String value) {
        if (value == null || value.length() != 36) {
            return false;
        }
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    private String getOrCreateSessionId(HttpServletRequest request, HttpServletResponse response) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (VISITOR_COOKIE_NAME.equals(cookie.getName()) && isValidVisitorId(cookie.getValue())) {
                    return cookie.getValue();
                }
            }
        }

        String newSessionId = UUID.randomUUID().toString();
        Cookie cookie = new Cookie(VISITOR_COOKIE_NAME, newSessionId);
        cookie.setMaxAge(COOKIE_MAX_AGE);
        cookie.setPath("/");
        cookie.setHttpOnly(true);
        response.addCookie(cookie);

        return newSessionId;
    }

    public record PageViewRequest(String path) {
    }
}
