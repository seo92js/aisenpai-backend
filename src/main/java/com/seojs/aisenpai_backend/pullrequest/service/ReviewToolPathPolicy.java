package com.seojs.aisenpai_backend.pullrequest.service;

import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * AI에 전달하거나 AI 도구가 요청한 경로를 검증한다.
 *
 * PR diff는 외부 기여자가 작성할 수 있으므로 LLM이 프롬프트 인젝션으로 임의 경로를 요청할 수 있다.
 * - 경로 조작(.., 절대 경로, URI 예약 문자)을 거부해 다른 GitHub API 경로로 새는 것을 막는다.
 * - 비밀 파일 패턴과 저장소 ignore 설정에 걸리는 파일은 LLM(외부 API)으로 전송하지 않는다.
 */
final class ReviewToolPathPolicy {
    /** 비밀 파일 패턴 (소문자 기준, 대소문자 구분 없이 비교) */
    static final List<String> SENSITIVE_PATTERNS = List.of(
            ".env*", "*.pem", "*.key", "*.p12", "*.pfx", "*.jks", "*.keystore",
            "id_rsa*", "id_ed25519*", "id_ecdsa*", ".npmrc", ".pypirc", ".netrc", "*.tfstate", "*.tfvars");
    private static final List<PathMatcher> SENSITIVE_MATCHERS = ReviewPathUtils.buildIgnoreMatchers(SENSITIVE_PATTERNS);
    private static final int MAX_PATH_LENGTH = 1024;

    private final List<PathMatcher> ignoreMatchers;

    ReviewToolPathPolicy(List<String> ignorePatterns) {
        List<PathMatcher> matchers = new ArrayList<>();
        if (ignorePatterns != null) {
            for (String pattern : ignorePatterns) {
                try {
                    matchers.addAll(ReviewPathUtils.buildIgnoreMatchers(List.of(pattern)));
                } catch (RuntimeException e) {
                    // 잘못된 사용자 패턴 하나 때문에 리뷰 전체가 실패하지 않도록 무시
                }
            }
        }
        this.ignoreMatchers = List.copyOf(matchers);
    }

    /**
     * 비밀 파일 여부 (.ENV, Server.PEM 같은 대소문자 변형 포함)
     */
    boolean isSensitive(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        try {
            var lowerCasePath = Paths.get(path.trim().toLowerCase(Locale.ROOT));
            return SENSITIVE_MATCHERS.stream().anyMatch(matcher -> matcher.matches(lowerCasePath));
        } catch (RuntimeException e) {
            return true; // 해석할 수 없는 경로는 안전하게 민감 파일로 취급
        }
    }

    /**
     * @return 거부 사유. 허용되는 경로면 null.
     */
    String rejectionReason(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return "empty path";
        }
        String path = rawPath.trim();
        if (path.length() > MAX_PATH_LENGTH) {
            return "path too long";
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (Character.isISOControl(c) || c == '\\' || c == '?' || c == '#' || c == '%' || c == '{' || c == '}') {
                return "invalid characters";
            }
        }
        if (path.startsWith("/")) {
            return "absolute path";
        }
        for (String segment : path.split("/")) {
            if (segment.equals("..") || segment.equals(".")) {
                return "path traversal";
            }
        }
        if (isSensitive(path) || ignoreMatchers.stream().anyMatch(matcher -> matcher.matches(Paths.get(path)))) {
            return "sensitive or ignored file";
        }
        return null;
    }
}
