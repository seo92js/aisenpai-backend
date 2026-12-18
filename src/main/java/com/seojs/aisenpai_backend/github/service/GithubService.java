package com.seojs.aisenpai_backend.github.service;

import com.seojs.aisenpai_backend.ai.service.AiService;
import com.seojs.aisenpai_backend.pullrequest.service.CodeGraphIndexService;
import com.seojs.aisenpai_backend.exception.GitHubApiEx;
import com.seojs.aisenpai_backend.exception.GithubRateLimitEx;
import com.seojs.aisenpai_backend.exception.GithubAccountNotFoundEx;
import com.seojs.aisenpai_backend.exception.WebhookRegistrationEx;
import com.seojs.aisenpai_backend.github.dto.*;
import com.seojs.aisenpai_backend.github.entity.GithubAccount;
import com.seojs.aisenpai_backend.github.repository.GithubAccountRepository;
import com.seojs.aisenpai_backend.pullrequest.repository.PullRequestRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.nio.charset.StandardCharsets;
import tools.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@RequiredArgsConstructor
@Service
public class GithubService {
    private static final int GITHUB_PAGE_SIZE = 100;
    /** GitHub 검색 쿼리 최대 길이는 256자. 뒤에 붙는 repo: qualifier 길이를 고려해 여유를 둔다. */
    private static final int MAX_SEARCH_QUERY_CHARS = 128;
    /** 단어 경계(따옴표, 괄호, - 등 포함) 뒤에 오는 repo:/org:/user: qualifier */
    private static final Pattern SEARCH_SCOPE_QUALIFIER = Pattern.compile("(?i)(?:^|[^\\w])(?:repo|org|user):");

    private final WebClient.Builder webClientBuilder;
    private final GithubAccountRepository githubAccountRepository;
    private final TokenEncryptionService tokenEncryptionService;
    private final PullRequestRepository pullRequestRepository;
    private final AiService aiService;
    private final RepositoryAiSettingsService repositoryAiSettingsService;
    private final RepositoryCacheService repositoryCacheService;
    @Qualifier("githubApiExecutor")
    private final Executor githubApiExecutor;
    private final CodeGraphIndexService codeGraphIndexService;

    @Value("${github.webhook.url}")
    private String webhookUrl;

    /**
     * 사용자의 GitHub 저장소 목록을 조회
     */
    public List<GitRepositoryResponseDto> getRepositories(String accessToken) {
        return webClientBuilder.build()
                .get()
                .uri(uriBuilder -> uriBuilder
                        .scheme("https")
                        .host("api.github.com")
                        .path("/user/repos")
                        .queryParam("per_page", GITHUB_PAGE_SIZE)
                        .queryParam("sort", "updated")
                        .queryParam("direction", "desc")
                        .build())
                .header("Authorization", "Bearer " + accessToken)
                .retrieve()
                .bodyToFlux(GitRepositoryResponseDto.class)
                .collectList()
                .block();
    }

    /**
     * 특정 저장소의 ID를 GitHub API로 조회
     */
    public Long getRepositoryId(String accessToken, String owner, String repo) {
        GitRepositoryResponseDto repository = getRepository(accessToken, owner, repo);
        return repository != null ? repository.getId() : null;
    }

    public GitRepositoryResponseDto getRepository(String accessToken, String owner, String repo) {
        try {
            return webClientBuilder.build()
                    .get()
                    .uri("https://api.github.com/repos/{owner}/{repo}", owner, repo)
                    .header("Authorization", "Bearer " + accessToken)
                    .retrieve()
                    .bodyToMono(GitRepositoryResponseDto.class)
                    .block();
        } catch (Exception e) {
            throw handleGitHubException("Failed to get repository: " + owner + "/" + repo, e);
        }
    }

    /**
     * 특정 저장소에 지정된 webhook이 등록되어 있는지 확인
     */
    public boolean isWebhook(String accessToken, String owner, String repo) {
        List<WebhookResponseDto> webhooks = webClientBuilder.build()
                .get()
                .uri("https://api.github.com/repos/{owner}/{repo}/hooks", owner, repo)
                .header("Authorization", "Bearer " + accessToken)
                .retrieve()
                .bodyToFlux(WebhookResponseDto.class)
                .collectList()
                .block();

        if (webhooks != null) {
            return webhooks.stream()
                    .anyMatch(hook -> {
                        Object configUrl = hook.getConfig().get("url");
                        return configUrl != null && configUrl.toString().equals(webhookUrl);
                    });
        }

        return false;
    }

    /**
     * 사용자의 모든 저장소와 각 저장소의 webhook 등록 상태를 조회 (병렬 처리)
     */
    @Cacheable(value = "repositories", key = "#accessToken")
    public List<GitRepositoryWithWebhookResponseDto> getRepositoriesWithWebhookStatus(String accessToken) {
        List<GitRepositoryResponseDto> repositories = getRepositories(accessToken);

        List<CompletableFuture<GitRepositoryWithWebhookResponseDto>> futures = repositories.stream()
                .map(repo -> CompletableFuture.supplyAsync(() -> {
                    boolean hasWebhook = repo.hasAdminPermission()
                            && isWebhook(accessToken, repo.getOwner(), repo.getName());
                    boolean existsOpenPr = pullRequestRepository.existsOpenPrByRepositoryId(repo.getId());

                    return GitRepositoryWithWebhookResponseDto.builder()
                            .repository(repo)
                            .hasWebhook(hasWebhook)
                            .existsOpenPullRequest(existsOpenPr)
                            .build();
                }, githubApiExecutor))
                .toList();

        return futures.stream()
                .map(CompletableFuture::join)
                .sorted((r1, r2) -> {
                    // Open PR이 있는 경우 최우선
                    if (r1.isExistsOpenPullRequest() != r2.isExistsOpenPullRequest()) {
                        return r1.isExistsOpenPullRequest() ? -1 : 1;
                    }
                    // 최근 수정일 순 (내림차순)
                    String t1 = r1.getRepository().getUpdatedAt();
                    String t2 = r2.getRepository().getUpdatedAt();

                    if (t1 == null && t2 == null)
                        return 0;
                    if (t1 == null)
                        return 1;
                    if (t2 == null)
                        return -1;

                    return t2.compareTo(t1);
                })
                .collect(Collectors.toList());
    }

    /**
     * 로그인 아이디로 accessToken 조회
     */
    @Transactional(readOnly = true)
    public String findAccessTokenByLoginId(String loginId) {
        return githubAccountRepository.findByLoginId(loginId)
                .map(account -> tokenEncryptionService.decryptToken(account.getAccessToken()))
                .orElseThrow(() -> new GithubAccountNotFoundEx("No accessToken for loginId: " + loginId));
    }

    /**
     * 로그인 아이디로 GithubAccount 조회 - 존재하지 않으면 예외 발생
     */
    @Transactional(readOnly = true)
    public GithubAccount findByLoginIdOrThrow(String loginId) {
        return githubAccountRepository.findByLoginId(loginId)
                .orElseThrow(() -> new GithubAccountNotFoundEx("GithubAccount not found for loginId: " + loginId));
    }

    /**
     * OpenAI API 키 유효성 검증
     */
    public boolean validateOpenAiKey(String openAiKey) {
        return aiService.validateApiKey(openAiKey);
    }

    /**
     * PR의 변경된 파일 목록 조회
     */
    public List<ChangedFileDto> getChangedFiles(String accessToken, String owner, String repo, int prNumber) {
        try {
            List<ChangedFileDto> files = new ArrayList<>();
            int page = 1;
            while (true) {
                int currentPageNumber = page;
                ChangedFileDto[] pageFiles = webClientBuilder.build()
                        .get()
                        .uri(uriBuilder -> uriBuilder
                                .scheme("https")
                                .host("api.github.com")
                                .path("/repos/{owner}/{repo}/pulls/{prNumber}/files")
                                .queryParam("per_page", GITHUB_PAGE_SIZE)
                                .queryParam("page", currentPageNumber)
                                .build(owner, repo, prNumber))
                        .header("Authorization", "Bearer " + accessToken)
                        .header("Accept", "application/vnd.github.v3+json")
                        .retrieve()
                        .bodyToMono(ChangedFileDto[].class)
                        .block();

                List<ChangedFileDto> currentPage = pageFiles == null ? List.of() : Arrays.asList(pageFiles);
                files.addAll(currentPage);
                if (currentPage.size() < GITHUB_PAGE_SIZE) {
                    break;
                }
                page++;
            }
            log.info("Fetched changed files for {}/{} PR #{}: count={}", owner, repo, prNumber, files.size());
            return files;
        } catch (GithubRateLimitEx e) {
            throw e;
        } catch (Exception e) {
            throw handleGitHubException("Failed to get changed files", e);
        }
    }

    /**
     * PR의 상세 정보(base, head branch SHA 포함)를 조회
     */
    public PullRequestInfoDto getPullRequestInfo(String accessToken, String owner, String repo, int prNumber) {
        try {
            return webClientBuilder.build()
                    .get()
                    .uri("https://api.github.com/repos/{owner}/{repo}/pulls/{prNumber}", owner, repo, prNumber)
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Accept", "application/vnd.github.v3+json")
                    .retrieve()
                    .bodyToMono(PullRequestInfoDto.class)
                    .block();
        } catch (Exception e) {
            log.error("Failed to fetch PR info for {}/{} PR #{}", owner, repo, prNumber, e);
            throw handleGitHubException("Failed to get PR info", e);
        }
    }

    /**
     * 특정 ref 기준 파일 내용을 조회한다.
     */
    public String getFileContent(String accessToken, String owner, String repo, String path, String ref) {
        try {
            GithubContentResponseDto response = webClientBuilder.build()
                    .get()
                    .uri(uriBuilder -> uriBuilder
                            .scheme("https")
                            .host("api.github.com")
                            .path("/repos/{owner}/{repo}/contents/")
                            .path(path)
                            .queryParam("ref", ref)
                            .build(owner, repo))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Accept", "application/vnd.github.v3+json")
                    .retrieve()
                    .bodyToMono(GithubContentResponseDto.class)
                    .block();

            if (response == null || response.getContent() == null) {
                return null;
            }

            if ("base64".equalsIgnoreCase(response.getEncoding())) {
                String normalizedContent = response.getContent().replaceAll("\\s", "");
                return new String(Base64.getDecoder().decode(normalizedContent), StandardCharsets.UTF_8);
            }

            return response.getContent();
        } catch (Exception e) {
            log.error("Failed to fetch file content for {}/{} {} at {}: {}", owner, repo, path, ref, e.getMessage());
            throw handleGitHubException("Failed to get file content", e);
        }
    }

    /**
     * Github PR에 댓글 게시
     */
    public void postPRComment(String accessToken, String owner, String repo, int prNumber, String body) {
        Map<String, String> requestBody = new HashMap<>();
        requestBody.put("body", body);

        try {
            webClientBuilder.build()
                    .post()
                    .uri("https://api.github.com/repos/{owner}/{repo}/issues/{prNumber}/comments", owner, repo,
                            prNumber)
                    .header("Authorization", "Bearer " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(requestBody)
                    .retrieve()
                    .toBodilessEntity()
                    .block();

            log.info("Posted review comment to PR #{} in {}/{}", prNumber, owner, repo);
        } catch (Exception e) {
            log.error("Failed to post comment to PR #{} in {}/{}: {}", prNumber, owner, repo, e.getMessage());
            throw handleGitHubException("Failed to post PR comment", e);
        }
    }

    /**
     * 특정 브랜치(또는 커밋 SHA)의 파일 트리 구조(목록)를 가져옵니다.
     * recursive=true 전달 시 하위 디렉토리 트리를 한 번에 다 가져옵니다. (단일 API 호출)
     */
    public GitTreeResponseDto getRepositoryTree(String accessToken, String owner, String repo, String treeSha,
            boolean recursive) {
        try {
            String uri = "https://api.github.com/repos/{owner}/{repo}/git/trees/{treeSha}";
            if (recursive) {
                uri += "?recursive=1";
            }

            return webClientBuilder.build()
                    .get()
                    .uri(uri, owner, repo, treeSha)
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Accept", "application/vnd.github.v3+json")
                    .retrieve()
                    .bodyToMono(GitTreeResponseDto.class)
                    .block();
        } catch (Exception e) {
            log.error("Failed to fetch repository tree for {}/{} at {}: {}", owner, repo, treeSha, e.getMessage());
            throw handleGitHubException("Failed to fetch repository tree", e);
        }
    }

    /**
     * GitHub Code Search API를 사용하여 저장소 내부의 코드를 검색합니다.
     */
    public JsonNode searchCode(String accessToken, String owner, String repo, String query) {
        try {
            String q = sanitizeSearchQuery(query) + " repo:" + owner + "/" + repo;
            return webClientBuilder.build()
                    .get()
                    .uri(uriBuilder -> uriBuilder
                            .scheme("https")
                            .host("api.github.com")
                            .path("/search/code")
                            .queryParam("q", "{q}")
                            .build(q))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Accept", "application/vnd.github.v3+json")
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .block();
        } catch (Exception e) {
            log.error("Failed to search code in {}/{} for query '{}': {}", owner, repo, query, e.getMessage());
            throw handleGitHubException("Failed to search code", e);
        }
    }

    /**
     * 검색 범위를 바꾸는 qualifier(repo:, org:, user:)를 제거한다.
     * GitHub는 repo: qualifier가 여러 개면 OR로 해석하므로, 그대로 두면 LLM(프롬프트 인젝션)이
     * 토큰 소유자의 다른 저장소까지 검색할 수 있다.
     */
    public static String sanitizeSearchQuery(String query) {
        if (query == null) {
            return "";
        }
        // 따옴표/괄호로 감싸는 우회를 막기 위해 qualifier가 포함된 토큰은 통째로 제거한다
        String sanitized = Arrays.stream(query.trim().split("\\s+"))
                .filter(token -> !SEARCH_SCOPE_QUALIFIER.matcher(token).find())
                .collect(Collectors.joining(" "));
        return sanitized.length() > MAX_SEARCH_QUERY_CHARS
                ? sanitized.substring(0, MAX_SEARCH_QUERY_CHARS)
                : sanitized;
    }

    /**
     * Github PR에 인라인 리뷰 게시 (Review API 사용)
     */
    public void postPRReview(String accessToken, String owner, String repo, int prNumber,
            GithubReviewRequestDto reviewRequest) {
        try {
            webClientBuilder.build()
                    .post()
                    .uri("https://api.github.com/repos/{owner}/{repo}/pulls/{prNumber}/reviews", owner, repo, prNumber)
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Accept", "application/vnd.github.v3+json")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(reviewRequest)
                    .retrieve()
                    .toBodilessEntity()
                    .block();

            log.info("Posted inline review to PR #{} in {}/{}", prNumber, owner, repo);
        } catch (Exception e) {
            log.error("Failed to post inline review to PR #{} in {}/{}: {}", prNumber, owner, repo, e.getMessage());
            throw handleGitHubException("Failed to post PR review", e);
        }
    }

    /**
     * Webhook 생성 요청 DTO 생성
     */
    private WebhookCreateRequestDto createWebhookRequest(String webhookSecret) {
        Map<String, String> config = new HashMap<>();
        config.put("url", webhookUrl);
        config.put("content_type", "json");
        config.put("insecure_ssl", "0");
        config.put("secret", webhookSecret);

        List<String> events = List.of("push", "pull_request");

        return WebhookCreateRequestDto.builder()
                .name("web")
                .config(config)
                .events(events)
                .active(true)
                .build();
    }

    /**
     * 웹훅 등록 (기존 웹훅이 있다면 삭제 후 재등록)
     */
    public void registerWebhook(String accessToken, String requesterLogin, String owner, String repository) {
        GithubAccount account = findByLoginIdOrThrow(requesterLogin);
        GitRepositoryResponseDto repositoryInfo = getRepository(accessToken, owner, repository);
        if (repositoryInfo == null || !repositoryInfo.hasAdminPermission()) {
            throw new SecurityException("Repository admin permission is required to register webhook.");
        }

        // 기존 웹훅 삭제 (중복 방지 및 시크릿 갱신)
        deleteExistingWebhook(accessToken, owner, repository);

        WebhookCreateRequestDto request = createWebhookRequest(account.getWebhookSecret());

        try {
            webClientBuilder.build()
                    .post()
                    .uri("https://api.github.com/repos/{owner}/{repo}/hooks", owner, repository)
                    .header("Authorization", "Bearer " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(request)
                    .retrieve()
                    .toBodilessEntity()
                    .block();

            repositoryAiSettingsService.registerWebhookSettings(repositoryInfo.getId(), owner, repository, account);
            repositoryCacheService.evictAll();
            log.info("Webhook registered for {}/{}", owner, repository);

            // 자동 첫 색인 제출
            try {
                String defaultBranchName = getDefaultBranch(accessToken, owner, repository);
                String latestSha = getLatestCommitSha(accessToken, owner, repository, defaultBranchName);
                if (latestSha != null && !latestSha.isBlank()) {
                    codeGraphIndexService.submitIndexingTask(repositoryInfo.getId(), "refs/heads/" + defaultBranchName, latestSha, true);
                    log.info("Automatically triggered initial indexing task for {}/{} (branch: {}, commit: {})", 
                            owner, repository, defaultBranchName, latestSha);
                }
            } catch (Exception ex) {
                log.warn("Failed to automatically trigger initial indexing for {}/{}: {}", owner, repository, ex.getMessage());
            }
        } catch (Exception e) {
            throw new WebhookRegistrationEx("Error occurred during webhook registration", e);
        }
    }

    /**
     * 기존에 등록된 웹훅이 있다면 삭제
     */
    private void deleteExistingWebhook(String accessToken, String owner, String repo) {
        try {
            List<WebhookResponseDto> webhooks = webClientBuilder.build()
                    .get()
                    .uri("https://api.github.com/repos/{owner}/{repo}/hooks", owner, repo)
                    .header("Authorization", "Bearer " + accessToken)
                    .retrieve()
                    .bodyToFlux(WebhookResponseDto.class)
                    .collectList()
                    .block();

            if (webhooks != null) {
                for (WebhookResponseDto hook : webhooks) {
                    Object configUrl = hook.getConfig().get("url");
                    if (configUrl != null && configUrl.toString().equals(webhookUrl)) {
                        webClientBuilder.build()
                                .delete()
                                .uri("https://api.github.com/repos/{owner}/{repo}/hooks/{hookId}", owner, repo,
                                        hook.getId())
                                .header("Authorization", "Bearer " + accessToken)
                                .retrieve()
                                .toBodilessEntity()
                                .block();
                    }
                }
            }
        } catch (Exception e) {
            // 삭제 실패하더라도 등록 시도 (GitHub에서 중복 에러 뱉으면 그때 실패 처리)
        }
    }

    /**
     * 특정 저장소의 디폴트 브랜치 이름과 최신 커밋 SHA를 조회
     */
    public String getDefaultBranch(String accessToken, String owner, String repo) {
        try {
            Map<?, ?> repoInfo = webClientBuilder.build()
                    .get()
                    .uri("https://api.github.com/repos/{owner}/{repo}", owner, repo)
                    .header("Authorization", "Bearer " + accessToken)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block();
            return repoInfo != null ? repoInfo.get("default_branch").toString() : "main";
        } catch (Exception e) {
            log.warn("Failed to fetch default branch name for {}/{}: {}", owner, repo, e.getMessage());
            return "main";
        }
    }

    /**
     * 특정 저장소 특정 브랜치의 최신 커밋 SHA를 조회
     */
    public String getLatestCommitSha(String accessToken, String owner, String repo, String branch) {
        try {
            Map<?, ?> commitInfo = webClientBuilder.build()
                    .get()
                    .uri("https://api.github.com/repos/{owner}/{repo}/commits/{branch}", owner, repo, branch)
                    .header("Authorization", "Bearer " + accessToken)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block();
            return commitInfo != null ? commitInfo.get("sha").toString() : null;
        } catch (Exception e) {
            throw handleGitHubException("Failed to get latest commit SHA for branch: " + branch, e);
        }
    }

    private GitHubApiEx handleGitHubException(String baseMessage, Exception e) {
        StringBuilder sb = new StringBuilder(baseMessage);
        if (e.getMessage() != null) {
            sb.append(" (").append(e.getMessage()).append(")");
        }
        if (e instanceof WebClientResponseException wcre) {
            String body = wcre.getResponseBodyAsString();
            if (body != null && !body.isBlank()) {
                sb.append(" [Status: ").append(wcre.getStatusCode())
                  .append(", Body: ").append(body).append("]");
            } else {
                sb.append(" [Status: ").append(wcre.getStatusCode()).append("]");
            }
        }
        Throwable cause = e.getCause();
        if (cause != null && cause.getMessage() != null && !cause.getMessage().equals(e.getMessage())) {
            sb.append(" [Cause: ").append(cause.getMessage()).append("]");
        }
        return new GitHubApiEx(sb.toString(), e);
    }
}
