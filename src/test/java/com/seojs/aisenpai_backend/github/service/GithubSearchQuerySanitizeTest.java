package com.seojs.aisenpai_backend.github.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GithubSearchQuerySanitizeTest {

    @Test
    void removesScopeQualifiersThatCouldWidenSearch() {
        assertEquals("secret", GithubService.sanitizeSearchQuery("secret repo:victim/private"));
        assertEquals("password", GithubService.sanitizeSearchQuery("org:victim password"));
        assertEquals("token", GithubService.sanitizeSearchQuery("token user:someone -repo:x (org:y)"));
        assertEquals("password", GithubService.sanitizeSearchQuery("\"\"repo:victim/secret password"));
        assertEquals("password", GithubService.sanitizeSearchQuery("x\"repo:other/r password"));
        assertEquals("password", GithubService.sanitizeSearchQuery("REPO:victim/secret password"));
    }

    @Test
    void keepsNormalQueriesAndNonScopeQualifiers() {
        assertEquals("class App language:java", GithubService.sanitizeSearchQuery("class App language:java"));
        assertEquals("myrepo:value", GithubService.sanitizeSearchQuery("myrepo:value"));
        // 코드 검색에 흔한 "owner: string" 같은 필드 선언은 유지
        assertEquals("owner: string", GithubService.sanitizeSearchQuery("owner: string"));
        assertEquals("UserDto", GithubService.sanitizeSearchQuery("user: UserDto"));
        assertEquals("", GithubService.sanitizeSearchQuery(null));
    }

    @Test
    void limitsQueryLength() {
        assertTrue(GithubService.sanitizeSearchQuery("a".repeat(500)).length() <= 128);
    }
}
