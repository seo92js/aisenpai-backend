package com.seojs.aisenpai_backend.pullrequest.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.seojs.aisenpai_backend.ai.advisor.CriticFilterAdvisor;
import com.seojs.aisenpai_backend.ai.service.AiService;
import com.seojs.aisenpai_backend.github.dto.AiReviewResponseDto;
import com.seojs.aisenpai_backend.github.dto.ChangedFileDto;
import com.seojs.aisenpai_backend.github.service.GithubService;
import com.seojs.aisenpai_backend.github.service.TokenEncryptionService;
import com.seojs.aisenpai_backend.pullrequest.dto.AutoReviewRequestedEvent;
import com.seojs.aisenpai_backend.pullrequest.dto.ReviewRequestDto;
import com.seojs.aisenpai_backend.pullrequest.entity.PullRequest.ReviewStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import lombok.Getter;
import lombok.Setter;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

@RequiredArgsConstructor
@Component
@Slf4j
public class PullRequestReviewListener {
    private static final String CRITIC_SYSTEM_PROMPT = """
            당신은 AI 코드 리뷰 코멘트 필터링 시스템(Critic)입니다.
            입력으로 전달된 리뷰 코멘트 목록(JSON)에서 아래 규칙을 위반한 코멘트를 지워내고 필터링된 결과만 JSON으로 반환하세요.

            [필터링 제약 조건]
            1. 추측성 지적 제거:
               - "~일 경우 위험합니다", "~할 수 있습니다", "~로 보입니다", "주의가 필요합니다"와 같이 실제 버그가 확인되지 않고 가정을 전제로 경고하는 코멘트는 제거하세요.
            2. 단위 테스트 요구 제거:
               - "단위 테스트를 추가하여 정확성을 높이세요" 등 기능 오류가 없음에도 테스트 작성을 요구하는 코멘트는 제거하세요.
            3. 기술적 오탐 제거:
               - 프레임워크 스펙(예: React Query의 enabled 옵션 등)을 오해하여 발생할 수 없는 런타임 에러를 경고하는 코멘트는 제거하세요.

            [출력 형식]
            - 반드시 마크다운 블록(```json) 없이 순수한 JSON 문자열로만 응답하세요.
            - 모든 코멘트가 필터링되었거나 지적할 내용이 없으면 comments는 빈 배열( [] )로 두고, generalReview도 비워두거나 간단히 필터링 완료 메시지만 적으세요.
            """;

    private static final String GITHUB_TOKEN_UNAVAILABLE = "GitHub access is unavailable for this review.";

    private final AiService aiService;
    private final ObjectMapper objectMapper;
    private final PullRequestService pullRequestService;
    private final TokenEncryptionService tokenEncryptionService;
    private final GithubService githubService;
    @Qualifier("reviewExecutor")
    private final Executor reviewExecutor;

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FilePathRequest {
        private String path;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CodeSearchRequest {
        private String query;
    }

    /**
     * 자동 리뷰: 웹훅 트랜잭션 커밋 후 리뷰 실행기에서 비동기로 실행한다.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onAutoReviewRequested(AutoReviewRequestedEvent event) {
        try {
            reviewExecutor.execute(() -> handleAutoReviewRequested(event));
        } catch (RejectedExecutionException e) {
            log.error("Auto review dropped because review executor is saturated. repositoryId={}, pr={}",
                    event.repositoryId(), event.prNumber());
            try {
                // 조용히 PENDING에 머물지 않도록 실패로 표시하고 알림 → 사용자가 수동 리뷰를 요청할 수 있다
                pullRequestService.failAutoReviewDispatch(event.repositoryId(), event.prNumber());
            } catch (Exception ex) {
                log.warn("Failed to mark auto review dispatch failure. repositoryId={}, pr={}: {}",
                        event.repositoryId(), event.prNumber(), ex.getMessage());
            }
        }
    }

    void handleAutoReviewRequested(AutoReviewRequestedEvent event) {
        try {
            pullRequestService.runAutoReview(event.repositoryId(), event.prNumber());
        } catch (Exception e) {
            log.warn("Auto review failed for repositoryId={}, PR #{}: {}", event.repositoryId(), event.prNumber(),
                    e.getMessage());
        }
    }

    /**
     * 리뷰 시작 트랜잭션(IN_PROGRESS 전이)이 커밋된 뒤에만 LLM을 호출한다.
     * 커밋 전에 실행되거나 롤백된 요청에 대해 비용이 발생하는 것을 막는다.
     *
     * {@code @Async} 대신 직접 실행기에 제출한다. AFTER_COMMIT 리스너의 예외는 Spring이 로그만 남기고 삼키므로,
     * {@code @Async}로는 실행기 포화(작업 거부) 시 PR이 IN_PROGRESS로 남는 것을 감지할 수 없다.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onReviewRequested(ReviewRequestDto dto) {
        try {
            reviewExecutor.execute(() -> handleReviewRequested(dto));
        } catch (RejectedExecutionException e) {
            log.error("Review dropped because review executor is saturated. repositoryId={}, pr={}, run={}",
                    dto.getRepositoryId(), dto.getPrNumber(), dto.getReviewRunId());
            pullRequestService.failReviewDispatch(dto.getRepositoryId(), dto.getPrNumber(),
                    dto.getReviewStartedHeadSha(), dto.getReviewRunId());
        }
    }

    /**
     * 검색 결과에서 민감/제외 파일을 제거한다. (listDirectory, fetchFileContent와 같은 정책)
     */
    static JsonNode filterSearchResults(JsonNode result, ReviewToolPathPolicy pathPolicy) {
        if (result instanceof ObjectNode object && object.get("items") instanceof ArrayNode items) {
            ArrayNode allowed = items.arrayNode();
            for (JsonNode item : items) {
                String path = item.path("path").asString("");
                if (pathPolicy.rejectionReason(path) == null) {
                    allowed.add(item);
                }
            }
            object.set("items", allowed);
        }
        return result;
    }

    public void handleReviewRequested(ReviewRequestDto dto) {
        List<ChangedFileDto> changedFiles = dto.getChangedFiles();
        Long repositoryId = dto.getRepositoryId();
        Integer prNumber = dto.getPrNumber();
        String model = dto.getModel();

        String systemPrompt = dto.getSystemPrompt();
        String encryptedKey = dto.getEncryptedOpenAiKey();

        try {
            String openApiKey = tokenEncryptionService.decryptToken(encryptedKey);
            String githubToken = dto.getEncryptedGithubToken() != null
                    ? tokenEncryptionService.decryptToken(dto.getEncryptedGithubToken())
                    : null;
            ReviewToolPathPolicy pathPolicy = new ReviewToolPathPolicy(dto.getIgnorePatterns());

            String owner = dto.getReviewContext() != null && dto.getReviewContext().getPullRequest() != null
                    ? dto.getReviewContext().getPullRequest().getOwner() : null;
            String repo = dto.getReviewContext() != null && dto.getReviewContext().getPullRequest() != null
                    ? dto.getReviewContext().getPullRequest().getRepo() : null;

            Map<String, Object> aiPayload = new HashMap<>();
            if (dto.getReviewContext() != null) {
                aiPayload.put("reviewContext", dto.getReviewContext());
            } else {
                aiPayload.put("changedFiles", changedFiles);
                if (dto.getRepositoryTree() != null) {
                    aiPayload.put("repositoryTree", dto.getRepositoryTree());
                }
            }

            String userPrompt = objectMapper.writeValueAsString(aiPayload);

            // 1. fetchFileContent 도구: PR head 기준 파일 내용. 민감/제외 경로는 거부한다.
            ToolCallback fetchFileContentTool = FunctionToolCallback.builder("fetchFileContent", (FilePathRequest req) -> {
                String path = req.getPath();
                String rejection = pathPolicy.rejectionReason(path);
                if (rejection != null) {
                    log.warn("Rejected AI file content request. path={}, reason={}", path, rejection);
                    return "Access denied for path: " + rejection;
                }
                if (githubToken == null) {
                    return GITHUB_TOKEN_UNAVAILABLE;
                }
                try {
                    log.info("AI dynamically requested file content for path: {}", path);
                    return githubService.getFileContent(githubToken, owner, repo, path.trim(), dto.getReviewStartedHeadSha());
                } catch (Exception e) {
                    log.warn("Failed to fetch file content in tool for path: {}: {}", path, e.getMessage());
                    return "Error fetching file: " + path;
                }
            })
            .description("PR 리뷰 진행 중 특정 파일의 전체 소스코드를 읽어옵니다. 추가 정보나 의존성 분석이 필요할 때만 선별적으로 호출하세요.")
            .inputType(FilePathRequest.class)
            .build();

            // 2. searchCode 도구: 검색 범위는 항상 리뷰 대상 저장소로 고정된다(GithubService.searchCode).
            ToolCallback searchCodeTool = FunctionToolCallback.builder("searchCode", (CodeSearchRequest req) -> {
                if (githubToken == null) {
                    return GITHUB_TOKEN_UNAVAILABLE;
                }
                if (GithubService.sanitizeSearchQuery(req.getQuery()).isBlank()) {
                    return "Search query must contain search terms. Scope qualifiers (repo:, org:, user:) are not allowed.";
                }
                try {
                    log.info("AI dynamically requested code search for query: {}", req.getQuery());
                    return filterSearchResults(githubService.searchCode(githubToken, owner, repo, req.getQuery()),
                            pathPolicy);
                } catch (Exception e) {
                    log.warn("Failed to search code in tool for query: {}: {}", req.getQuery(), e.getMessage());
                    return "Error searching code.";
                }
            })
            .description("프로젝트 전체 소스코드에서 특정 키워드, 클래스명, 함수명 등을 검색합니다.")
            .inputType(CodeSearchRequest.class)
            .build();

            // 3. listDirectory 도구 동적 정의
            ToolCallback listDirectoryTool = FunctionToolCallback.builder("listDirectory", (FilePathRequest req) -> {
                if (githubToken == null) {
                    return GITHUB_TOKEN_UNAVAILABLE;
                }
                try {
                    log.info("AI dynamically requested directory list for path: {}", req.getPath());
                    var treeDto = githubService.getRepositoryTree(githubToken, owner, repo, dto.getReviewStartedHeadSha(), true);
                    if (treeDto == null || treeDto.getTree() == null) {
                        return "Directory empty or tree not found.";
                    }
                    String targetDir = req.getPath() == null ? "" : req.getPath().trim();
                    if (targetDir.equals("/")) {
                        targetDir = "";
                    }
                    if (!targetDir.endsWith("/") && !targetDir.isEmpty()) {
                        targetDir += "/";
                    }
                    final String finalTargetDir = targetDir;
                    List<String> items = new ArrayList<>();
                    for (var item : treeDto.getTree()) {
                        String itemPath = item.getPath();
                        if (itemPath == null || pathPolicy.rejectionReason(itemPath) != null) {
                            continue; // 민감/제외 파일은 이름도 노출하지 않는다
                        }
                        if (finalTargetDir.isEmpty()) {
                            if (!itemPath.contains("/")) {
                                items.add(item.getType() + ": " + itemPath);
                            }
                        } else if (itemPath.startsWith(finalTargetDir)) {
                            String relativePath = itemPath.substring(finalTargetDir.length());
                            if (!relativePath.isEmpty() && !relativePath.contains("/")) {
                                items.add(item.getType() + ": " + relativePath);
                            }
                        }
                    }
                    if (items.isEmpty()) {
                        return "No items found in directory: " + req.getPath();
                    }
                    return String.join("\n", items);
                } catch (Exception e) {
                    log.warn("Failed to list directory in tool for path: {}: {}", req.getPath(), e.getMessage());
                    return "Error listing directory: " + req.getPath();
                }
            })
            .description("특정 디렉토리 경로(예: 'src/main/java')를 입력받아 그 아래에 있는 하위 디렉토리 및 파일 목록을 보여줍니다. 루트는 빈 값('') 혹은 '/'를 사용하세요.")
            .inputType(FilePathRequest.class)
            .build();

            // 4. fetchFilePatch 도구 동적 정의
            ToolCallback fetchFilePatchTool = FunctionToolCallback.builder("fetchFilePatch", (FilePathRequest req) -> {
                try {
                    log.info("AI dynamically requested file patch/diff for path: {}", req.getPath());
                    if (changedFiles == null) {
                        return "No changed files available.";
                    }
                    return changedFiles.stream()
                            .filter(file -> file.getFilename().equals(req.getPath()))
                            .map(ChangedFileDto::getPatch)
                            .findFirst()
                            .orElse("File not found or no diff (patch) available for path: " + req.getPath());
                } catch (Exception e) {
                    log.warn("Failed to fetch file patch in tool for path: {}: {}", req.getPath(), e.getMessage());
                    return "Error fetching file patch: " + req.getPath();
                }
            })
            .description("프롬프트 크기 한계로 인해 일부 또는 전부가 잘렸던(truncated) 특정 파일의 원본 Diff(Patch) 전체 내용을 가져옵니다.")
            .inputType(FilePathRequest.class)
            .build();

            // 5. 2차 Critic 필터 Advisor 정의
            CriticFilterAdvisor criticFilterAdvisor = new CriticFilterAdvisor(
                    aiService, openApiKey, CRITIC_SYSTEM_PROMPT, objectMapper
            );

            // 6. AI 호출 체인 구동 (Function Calling과 Advisor가 포함된 단일 호출)
            AiReviewResponseDto filteredReviewDto = aiService.callAiChatWithStructuredOutput(
                    openApiKey, systemPrompt, userPrompt, model, null, AiReviewResponseDto.class,
                    List.of(criticFilterAdvisor),
                    List.of(fetchFileContentTool, searchCodeTool, listDirectoryTool, fetchFilePatchTool)
            );

            String filteredReviewJson = objectMapper.writeValueAsString(filteredReviewDto);
            pullRequestService.updateAiReview(repositoryId, prNumber, filteredReviewJson, ReviewStatus.COMPLETED,
                    dto.getReviewStartedHeadSha(), dto.getReviewRunId(), dto.getReviewContext());
        } catch (Exception e) {
            String failureCode = ReviewFailureClassifier.codeFor(e);
            String failureMessage = ReviewFailureClassifier.messageFor(e);
            log.error("AI review failed. repositoryId={}, pr={}, reason={}", repositoryId, prNumber, failureCode, e);
            pullRequestService.updateAiReview(repositoryId, prNumber, failureMessage, ReviewStatus.FAILED,
                    dto.getReviewStartedHeadSha(), dto.getReviewRunId());
        }
    }
}
