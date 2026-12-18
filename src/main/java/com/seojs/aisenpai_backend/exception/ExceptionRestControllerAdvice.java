package com.seojs.aisenpai_backend.exception;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.TypeMismatchException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.reactive.function.client.WebClientResponseException;

/**
 * 상태 코드 규칙
 * - 401: 로그인/토큰 문제 → 프론트엔드가 재로그인 처리
 * - 403: 로그인은 되어 있으나 권한 부족
 * - 4xx: 클라이언트 요청 문제 (메시지 노출)
 * - 5xx: 서버/외부 API 문제 (내부 메시지는 로그에만 남기고 응답에는 일반 메시지)
 */
@Slf4j
@RestControllerAdvice
public class ExceptionRestControllerAdvice {

    private static final String INTERNAL_ERROR_MESSAGE = "요청 처리 중 오류가 발생했습니다.";

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<ErrorDto> runtime(RuntimeException e) {
        // Spring MVC 표준 예외(본문 파싱 실패, ResponseStatusException 등)는 원래 상태 코드를 유지
        if (e instanceof ErrorResponse errorResponse) {
            HttpStatusCode status = errorResponse.getStatusCode();
            log.warn("REQUEST_ERROR [{}] : {}", status.value(), e.getMessage());
            return ResponseEntity.status(status).body(new ErrorDto("RUNTIME_EX", e.getMessage()));
        }
        log.error("RUNTIME_EX : unhandled exception", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ErrorDto("RUNTIME_EX", INTERNAL_ERROR_MESSAGE));
    }

    /**
     * 잘못된 입력. 라이브러리 내부(Base64, UUID 파싱 등)에서 던진 예외일 수도 있으므로 메시지는 로그에만 남긴다.
     */
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(IllegalArgumentException.class)
    public ErrorDto illegalArgument(IllegalArgumentException e) {
        log.warn("BAD_REQUEST : {}", e.getMessage());
        return new ErrorDto("BAD_REQUEST", "요청 값이 올바르지 않습니다.");
    }

    /**
     * 요청 본문 파싱 실패, 경로/파라미터 타입 변환 실패 (예: /repositories/abc)
     */
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler({HttpMessageNotReadableException.class, TypeMismatchException.class})
    public ErrorDto malformedRequest(RuntimeException e) {
        log.warn("BAD_REQUEST : {}", e.getMessage());
        return new ErrorDto("BAD_REQUEST", "요청 형식이 올바르지 않습니다.");
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ErrorDto dataIntegrityViolation(DataIntegrityViolationException e) {
        // 입력 검증(Bean Validation)이 없어 클라이언트 입력 문제와 서버 버그(동시 insert 경합 등)를 구분할 수 없으므로
        // 원인 추적이 가능하도록 ERROR로 스택트레이스를 남긴다
        log.error("DATA_INTEGRITY_VIOLATION : {}", e.getMostSpecificCause().getMessage(), e);
        return new ErrorDto("BAD_REQUEST", "요청 값이 올바르지 않습니다.");
    }

    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ExceptionHandler(GithubAccountNotFoundEx.class)
    public ErrorDto githubAccountNotFound(GithubAccountNotFoundEx e) {
        return clientError("GITHUB_ACCOUNT_NOT_FOUND", e);
    }

    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ExceptionHandler(PullRequestNotFoundEx.class)
    public ErrorDto pullRequestNotFound(PullRequestNotFoundEx e) {
        return clientError("PULL_REQUEST_NOT_FOUND", e);
    }

    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ExceptionHandler(RuleNotFoundEx.class)
    public ErrorDto ruleNotFound(RuleNotFoundEx e) {
        return clientError("RULE_NOT_FOUND", e);
    }

    /**
     * 권한 부족. 401로 응답하면 프론트엔드가 세션 만료로 오인해 강제 로그아웃시키므로 403을 사용한다.
     */
    @ResponseStatus(HttpStatus.FORBIDDEN)
    @ExceptionHandler(SecurityException.class)
    public ErrorDto securityException(SecurityException e) {
        return clientError("SECURITY_VIOLATION", e);
    }

    /**
     * GitHub 응답 본문 등 내부 정보는 로그에만 남긴다.
     * GitHub가 4xx를 준 경우(권한 없음/없는 저장소 등)는 같은 의미의 상태 코드로 전달한다.
     */
    @ExceptionHandler(GitHubApiEx.class)
    public ResponseEntity<ErrorDto> gitHubApiException(GitHubApiEx e) {
        // GithubService는 대부분의 예외를 GitHubApiEx로 감싸므로 원인에 rate limit이 있으면 429로 전달
        if (hasCause(e, GithubRateLimitEx.class)) {
            log.warn("GITHUB_RATE_LIMIT : {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(new ErrorDto("GITHUB_RATE_LIMIT", "GitHub API rate limit exceeded."));
        }
        HttpStatus status = resolveGithubStatus(e);
        if (status.is5xxServerError()) {
            log.error("GITHUB_API_ERROR : {}", e.getMessage(), e);
        } else {
            log.warn("GITHUB_API_ERROR [{}] : {}", status.value(), e.getMessage());
        }
        return ResponseEntity.status(status)
                .body(new ErrorDto("GITHUB_API_ERROR", "GitHub API 요청에 실패했습니다."));
    }

    @ResponseStatus(HttpStatus.TOO_MANY_REQUESTS)
    @ExceptionHandler(GithubRateLimitEx.class)
    public ErrorDto githubRateLimitException(GithubRateLimitEx e) {
        return clientError("GITHUB_RATE_LIMIT", e);
    }

    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    @ExceptionHandler(WebhookProcessingEx.class)
    public ErrorDto webhookProcessingException(WebhookProcessingEx e) {
        return serverError("WEBHOOK_PROCESSING_ERROR", e);
    }

    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    @ExceptionHandler(TokenEncryptionEx.class)
    public ErrorDto tokenEncryptionException(TokenEncryptionEx e) {
        return serverError("TOKEN_ENCRYPTION_ERROR", e);
    }

    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    @ExceptionHandler(WebhookRegistrationEx.class)
    public ErrorDto webhookRegistrationException(WebhookRegistrationEx e) {
        return serverError("WEBHOOK_REGISTRATION_ERROR", e);
    }

    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    @ExceptionHandler(InvalidGithubTokenException.class)
    public ErrorDto invalidGithubToken(InvalidGithubTokenException e) {
        return clientError("INVALID_GITHUB_TOKEN", e);
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(OpenAiKeyNotSetEx.class)
    public ErrorDto openAiKeyNotSet(OpenAiKeyNotSetEx e) {
        return clientError("OPEN_AI_KEY_NOT_SET", e);
    }

    private ErrorDto clientError(String errorCode, RuntimeException e) {
        log.warn("{} : {}", errorCode, e.getMessage());
        return new ErrorDto(errorCode, e.getMessage());
    }

    private ErrorDto serverError(String errorCode, RuntimeException e) {
        log.error("{} : {}", errorCode, e.getMessage(), e);
        return new ErrorDto(errorCode, INTERNAL_ERROR_MESSAGE);
    }

    private static boolean hasCause(Throwable e, Class<? extends Throwable> type) {
        for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private HttpStatus resolveGithubStatus(GitHubApiEx e) {
        Throwable cause = e.getCause();
        while (cause != null) {
            if (cause instanceof WebClientResponseException wcre) {
                int code = wcre.getStatusCode().value();
                return switch (code) {
                    case 401 -> HttpStatus.UNAUTHORIZED;
                    case 403 -> HttpStatus.FORBIDDEN;
                    case 404 -> HttpStatus.NOT_FOUND;
                    case 422 -> HttpStatus.UNPROCESSABLE_CONTENT;
                    default -> HttpStatus.BAD_GATEWAY;
                };
            }
            cause = cause.getCause();
        }
        return HttpStatus.BAD_GATEWAY;
    }
}
