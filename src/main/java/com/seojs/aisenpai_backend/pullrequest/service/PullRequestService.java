
package com.seojs.aisenpai_backend.pullrequest.service;

import com.seojs.aisenpai_backend.exception.OpenAiKeyNotSetEx;
import com.seojs.aisenpai_backend.exception.PullRequestNotFoundEx;
import com.seojs.aisenpai_backend.exception.WebhookProcessingEx;
import tools.jackson.databind.ObjectMapper;
import com.seojs.aisenpai_backend.github.dto.AiReviewResponseDto;
import com.seojs.aisenpai_backend.github.dto.ChangedFileDto;
import com.seojs.aisenpai_backend.github.dto.GitTreeResponseDto;
import com.seojs.aisenpai_backend.github.dto.GithubReviewRequestDto;
import com.seojs.aisenpai_backend.github.dto.PullRequestInfoDto;
import com.seojs.aisenpai_backend.github.dto.ReviewCommentDto;
import com.seojs.aisenpai_backend.github.dto.WebhookPayloadDto;
import com.seojs.aisenpai_backend.github.entity.GithubAccount;
import com.seojs.aisenpai_backend.github.entity.RepositoryAiSettings;
import com.seojs.aisenpai_backend.github.service.GithubService;
import com.seojs.aisenpai_backend.github.service.RepositoryCacheService;
import com.seojs.aisenpai_backend.github.service.RepositoryAiSettingsService;
import com.seojs.aisenpai_backend.github.service.TokenEncryptionService;
import com.seojs.aisenpai_backend.github.service.WebhookSecurityService;
import com.seojs.aisenpai_backend.notification.entity.NotificationType;
import com.seojs.aisenpai_backend.notification.service.NotificationService;
import com.seojs.aisenpai_backend.pullrequest.dto.PullRequestResponseDto;
import com.seojs.aisenpai_backend.pullrequest.dto.ReviewContextDto;
import com.seojs.aisenpai_backend.pullrequest.dto.ReviewRequestDto;
import com.seojs.aisenpai_backend.pullrequest.entity.PullRequest;
import com.seojs.aisenpai_backend.pullrequest.entity.PullRequest.PullRequestState;
import com.seojs.aisenpai_backend.pullrequest.entity.PullRequest.ReviewStatus;
import com.seojs.aisenpai_backend.pullrequest.repository.PullRequestRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.nio.file.FileSystems;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.seojs.aisenpai_backend.pullrequest.dto.AutoReviewRequestedEvent;

import com.seojs.aisenpai_backend.github.dto.GithubApiCommentDto;

@Slf4j
@RequiredArgsConstructor
@Service
public class PullRequestService {
    private static final String STUCK_REVIEW_MESSAGE =
            "AI review failed: 리뷰 작업이 오래 응답하지 않아 실패 처리되었습니다. 다시 요청해 주세요.";
    private static final String REVIEW_DISPATCH_FAILED_MESSAGE =
            "AI review failed: 서버가 혼잡하여 리뷰를 시작하지 못했습니다. 잠시 후 다시 요청해 주세요.";

    private final PullRequestRepository pullRequestRepository;
    private final GithubService githubService;
    private final WebhookSecurityService webhookSecurityService;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final TokenEncryptionService tokenEncryptionService;
    private final NotificationService notificationService;
    private final ReviewContextService reviewContextService;
    private final ReviewFindingValidationService reviewFindingValidationService;
    private final RepositoryAiSettingsService repositoryAiSettingsService;
    private final RepositoryCacheService repositoryCacheService;
    private final CodeGraphIndexService codeGraphIndexService;
    private final PlatformTransactionManager transactionManager;

    /** 리뷰 시작 시점의 PR/설정 스냅샷 (트랜잭션 밖에서 사용하기 위해 값만 복사) */
    private record ReviewStartSnapshot(
            PullRequestInfoDto prInfo,
            String headSha,
            String encryptedOpenAiKey,
            String model,
            String systemPrompt,
            List<String> ignorePatterns,
            String detailLevel) {
    }

    private record AutoReviewTarget(String owner, String repositoryName, String accessToken, String model) {
    }

    /** 리뷰 결과를 GitHub에 게시할 계정/대상 저장소 */
    private record PostingTarget(String accessToken, String owner, String repositoryName) {
    }

    /** 트랜잭션 커밋 후 GitHub에 게시할 리뷰 */
    private record PendingGithubPost(
            PostingTarget target,
            Integer prNumber,
            AiReviewResponseDto aiResponse,
            List<ReviewCommentDto> enrichedComments) {
    }

    /**
     * PR 웹훅 이벤트를 처리하고 데이터베이스에 저장
     */
    @Transactional
    public void processAndSaveWebhook(String payload, String signature) {
        webhookSecurityService.validateWebhookSignature(payload, signature);
        processWebhookPayload(payload);
    }

    /**
     * 웹훅 페이로드 처리
     */
    private void processWebhookPayload(String payload) {
        try {
            WebhookPayloadDto webhookPayload = objectMapper.readValue(payload, WebhookPayloadDto.class);
            String action = webhookPayload.getAction();

            // PR 관련 액션만 처리
            if (isPrAction(action)) {
                savePullRequest(webhookPayload);
            }
        } catch (Exception e) {
            throw new WebhookProcessingEx("Webhook processing failed", e);
        }
    }

    /**
     * 특정 저장소의 PR 목록 조회 (owner/repo 기준 - GitHub API로 repositoryId 조회 후 사용)
     */
    @Transactional(readOnly = true)
    public List<PullRequestResponseDto> getPullRequestList(String owner, String repo, String accessToken) {
        Long repositoryId = githubService.getRepositoryId(accessToken, owner, repo);
        return pullRequestRepository
                .findByRepositoryIdOrderByUpdatedAtDesc(repositoryId).stream()
                .map(PullRequestResponseDto::fromEntity)
                .toList();
    }

    /**
     * PR 변경된 파일 목록 조회 (owner/repo 기준 - GitHub API로 repositoryId 조회 후 사용)
     */
    @Transactional(readOnly = true)
    public List<ChangedFileDto> getPullRequestWithChanges(String owner, String repo, Integer prNumber,
            String accessToken) {
        Long repositoryId = githubService.getRepositoryId(accessToken, owner, repo);
        findByRepositoryIdAndPrNumberOrThrow(repositoryId, prNumber); // 등록된 PR인지 확인
        return githubService.getChangedFiles(accessToken, owner, repo, prNumber);
    }

    /**
     * 특정 저장소의 특정 PR 번호로 조회 - 존재하지 않으면 예외 발생
     */
    private PullRequest findByRepositoryIdAndPrNumberOrThrow(Long repositoryId, Integer prNumber) {
        return pullRequestRepository
                .findByRepositoryIdAndPrNumber(repositoryId, prNumber)
                .orElseThrow(() -> new PullRequestNotFoundEx("Pull request not found for repositoryId: "
                        + repositoryId + ", prNumber: " + prNumber));
    }

    private PullRequest findWithLockByRepositoryIdAndPrNumberOrThrow(Long repositoryId, Integer prNumber) {
        return pullRequestRepository
                .findWithLockByRepositoryIdAndPrNumber(repositoryId, prNumber)
                .orElseThrow(() -> new PullRequestNotFoundEx("Pull request not found for repositoryId: "
                        + repositoryId + ", prNumber: " + prNumber));
    }

    /**
     * ai 리뷰 시작.
     *
     * GitHub API 호출(변경 파일, 트리, 파일 내용 수집)은 수 초가 걸리므로 PR row 락/DB 트랜잭션 밖에서 수행하고,
     * 상태 검사와 상태 전이만 짧은 트랜잭션에서 처리한다.
     * 1) 락 + 검사: PR 스냅샷 갱신, 리뷰 가능 여부 판단, 설정 스냅샷 확보
     * 2) 트랜잭션 밖: 리뷰 컨텍스트 수집
     * 3) 락 + 재검사: 그 사이 상태가 바뀌지 않았으면 IN_PROGRESS 전이 후 이벤트 발행(커밋 후 비동기 실행)
     */
    public boolean review(String owner, String repo, Integer prNumber, String accessToken, String model) {
        Long repositoryId = githubService.getRepositoryId(accessToken, owner, repo);

        ReviewStartSnapshot snapshot = inTransaction(txStatus -> {
            PullRequest pr = findWithLockByRepositoryIdAndPrNumberOrThrow(repositoryId, prNumber);
            // PR 정보는 락을 잡은 뒤 조회한다. 락 전에 조회하면 그 사이 커밋된 웹훅(새 head, closed)을
            // 오래된 값으로 덮어쓸 수 있다. (GitHub 호출 1회만 락 안에서 수행)
            PullRequestInfoDto prInfo = githubService.getPullRequestInfo(accessToken, owner, repo, prNumber);
            String currentHeadSha = extractHeadSha(prInfo, pr.getHeadSha());
            String currentBaseSha = extractBaseSha(prInfo, pr.getBaseSha());
            pr.updatePullRequestSnapshot(pr.getAction(), resolvePrState(prInfo, pr.getPrState()), currentHeadSha,
                    currentBaseSha);

            if (!isReviewable(pr, currentHeadSha)) {
                return null;
            }

            RepositoryAiSettings settings = repositoryAiSettingsService.getConfiguredForReview(repositoryId);
            if (!owner.equals(settings.getOwner()) || !repo.equals(settings.getRepositoryName())) {
                settings.updateRepository(owner, repo);
            }
            if (!hasText(settings.getOpenAiKey())) {
                throw new OpenAiKeyNotSetEx("OpenAI API key is not set for this repository.");
            }

            return new ReviewStartSnapshot(
                    prInfo,
                    currentHeadSha,
                    settings.getOpenAiKey(),
                    hasText(model) ? model : settings.getOpenaiModel(),
                    settings.buildSystemPrompt(),
                    List.copyOf(settings.getIgnorePatternsAsList()),
                    settings.getDetailLevel() != null ? settings.getDetailLevel().name() : null);
        });

        if (snapshot == null) {
            return false;
        }

        PullRequestInfoDto prInfo = snapshot.prInfo();
        List<ChangedFileDto> changedFiles = githubService.getChangedFiles(accessToken, owner, repo, prNumber);
        List<ChangedFileDto> filteredFiles = excludeSensitiveFiles(
                filterIgnoredFiles(changedFiles, snapshot.ignorePatterns()), prNumber);
        GitTreeResponseDto treeDto = fetchRepositoryTreeQuietly(accessToken, owner, repo, prNumber, prInfo);

        // 비밀 파일 패턴은 연관 파일 후보에서도 제외되도록 ignore 패턴에 합친다
        List<String> contextIgnorePatterns = new ArrayList<>(snapshot.ignorePatterns());
        contextIgnorePatterns.addAll(ReviewToolPathPolicy.SENSITIVE_PATTERNS);
        ReviewContextDto reviewContext = reviewContextService.buildReviewContext(repositoryId, accessToken, owner, repo, prNumber,
                prInfo, filteredFiles, treeDto, contextIgnorePatterns);
        ReviewContextDto.BudgetDto budget = reviewContext.getBudget();
        log.info("Review request context prepared. repositoryId={}, pr={}, model={}, detailLevel={}, changedFiles={}, "
                        + "relatedFiles={}, usedContentChars={}, usedContextChars={}",
                repositoryId, prNumber, snapshot.model(), snapshot.detailLevel(),
                reviewContext.getChangedFiles() != null ? reviewContext.getChangedFiles().size() : 0,
                reviewContext.getRelatedFiles() != null ? reviewContext.getRelatedFiles().size() : 0,
                budget != null ? budget.getUsedContentChars() : 0,
                budget != null ? budget.getUsedContextChars() : 0);
        String repositoryTreeString = reviewContext.getRepositoryTree() != null
                ? reviewContext.getRepositoryTree().getSummary()
                : null;

        String reviewRunId = UUID.randomUUID().toString();
        String encryptedGithubToken = tokenEncryptionService.encryptToken(accessToken);
        ReviewRequestDto reviewRequest = ReviewRequestDto.builder()
                .repositoryId(repositoryId)
                .prNumber(prNumber)
                .changedFiles(filteredFiles)
                .model(snapshot.model())
                .systemPrompt(snapshot.systemPrompt())
                .encryptedOpenAiKey(snapshot.encryptedOpenAiKey())
                .encryptedGithubToken(encryptedGithubToken)
                .ignorePatterns(snapshot.ignorePatterns())
                .repositoryTree(repositoryTreeString)
                .reviewStartedHeadSha(snapshot.headSha())
                .reviewRunId(reviewRunId)
                .reviewContext(reviewContext)
                .build();

        return Boolean.TRUE.equals(inTransaction(txStatus -> {
            PullRequest pr = findWithLockByRepositoryIdAndPrNumberOrThrow(repositoryId, prNumber);
            if (!isReviewable(pr, snapshot.headSha())) {
                return false;
            }
            if (!Objects.equals(pr.getHeadSha(), snapshot.headSha())) {
                log.info("Skipping review start for PR #{} because head moved while collecting context. "
                        + "collectedHead={}, currentHead={}", prNumber, snapshot.headSha(), pr.getHeadSha());
                return false;
            }
            pr.markReviewStarted(snapshot.headSha(), reviewRunId);
            // LLM 호출은 커밋 이후 이벤트 리스너(@TransactionalEventListener)에서 비동기로 수행
            eventPublisher.publishEvent(reviewRequest);
            return true;
        }));
    }

    /**
     * 리뷰 작업을 실행기에 제출하지 못했을 때(실행기 포화) IN_PROGRESS를 FAILED로 되돌린다.
     * 커밋이 끝난 트랜잭션의 AFTER_COMMIT 리스너에서 호출되므로 반드시 새 트랜잭션에서 실행한다.
     */
    public void failReviewDispatch(Long repositoryId, Integer prNumber, String reviewStartedHeadSha,
            String reviewRunId) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        template.executeWithoutResult(txStatus -> applyAiReviewResult(repositoryId, prNumber,
                REVIEW_DISPATCH_FAILED_MESSAGE, ReviewStatus.FAILED, reviewStartedHeadSha, reviewRunId, null, null,
                null));
    }

    /**
     * 자동 리뷰 작업을 실행기에 제출하지 못했을 때, 아직 리뷰가 시작되지 않은(PENDING) PR만 FAILED로 표시하고 알린다.
     * (그 사이 수동 리뷰가 시작됐다면 건드리지 않는다)
     */
    public void failAutoReviewDispatch(Long repositoryId, Integer prNumber) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        template.executeWithoutResult(txStatus -> {
            PullRequest pr = findWithLockByRepositoryIdAndPrNumberOrThrow(repositoryId, prNumber);
            if (pr.getStatus() != ReviewStatus.PENDING) {
                return;
            }
            pr.markReviewFailed(REVIEW_DISPATCH_FAILED_MESSAGE, pr.getHeadSha());
            notificationService.createNotification(notificationAccountFor(pr), NotificationType.REVIEW_FAILED, pr);
        });
    }

    /**
     * 자동 리뷰 실행 (웹훅 트랜잭션 커밋 후 비동기로 호출된다).
     */
    public void runAutoReview(Long repositoryId, Integer prNumber) {
        AutoReviewTarget target = inReadOnlyTransaction(txStatus -> {
            RepositoryAiSettings settings = repositoryAiSettingsService.getRequired(repositoryId);
            GithubAccount postingAccount = settings.getPostingAccount();
            if (!Boolean.TRUE.equals(settings.getAutoReviewEnabled()) || postingAccount == null) {
                return null;
            }
            return new AutoReviewTarget(settings.getOwner(), settings.getRepositoryName(),
                    tokenEncryptionService.decryptToken(postingAccount.getAccessToken()), settings.getOpenaiModel());
        });
        if (target == null) {
            return;
        }
        if (review(target.owner(), target.repositoryName(), prNumber, target.accessToken(), target.model())) {
            log.info("Auto review triggered for PR #{} in {}/{}", prNumber, target.owner(), target.repositoryName());
        }
    }

    private boolean isReviewable(PullRequest pr, String currentHeadSha) {
        if (pr.getPrState() != PullRequestState.OPEN) {
            log.info("Skipping review request for PR #{} because PR state is {}", pr.getPrNumber(), pr.getPrState());
            return false;
        }
        if (pr.getStatus() == ReviewStatus.IN_PROGRESS
                && Objects.equals(pr.getReviewStartedHeadSha(), currentHeadSha)) {
            log.info("Skipping duplicate review request for PR #{} at head {}", pr.getPrNumber(), currentHeadSha);
            return false;
        }
        return true;
    }

    private List<ChangedFileDto> filterIgnoredFiles(List<ChangedFileDto> changedFiles, List<String> ignorePatterns) {
        if (ignorePatterns.isEmpty()) {
            return changedFiles;
        }
        List<PathMatcher> matchers = ignorePatterns.stream()
                .map(this::convertUserPatternToGlob)
                .map(pattern -> FileSystems.getDefault().getPathMatcher("glob:" + pattern))
                .toList();
        return changedFiles.stream()
                .filter(file -> matchers.stream()
                        .noneMatch(matcher -> matcher.matches(Paths.get(file.getFilename()))))
                .toList();
    }

    /**
     * 비밀 파일(.env, *.pem 등)의 diff는 외부 LLM으로 보내지 않는다. (저장소 ignore 설정과 무관하게 항상 적용)
     */
    private List<ChangedFileDto> excludeSensitiveFiles(List<ChangedFileDto> files, Integer prNumber) {
        ReviewToolPathPolicy policy = new ReviewToolPathPolicy(List.of());
        List<ChangedFileDto> safeFiles = files.stream()
                .filter(file -> !policy.isSensitive(file.getFilename()))
                .toList();
        if (safeFiles.size() != files.size()) {
            log.warn("Excluded {} sensitive file(s) from AI review context for PR #{}",
                    files.size() - safeFiles.size(), prNumber);
        }
        return safeFiles;
    }

    private GitTreeResponseDto fetchRepositoryTreeQuietly(String accessToken, String owner, String repo,
            Integer prNumber, PullRequestInfoDto prInfo) {
        try {
            String targetTreeSha = "HEAD";
            if (prInfo != null && prInfo.getBase() != null && prInfo.getBase().getSha() != null) {
                targetTreeSha = prInfo.getBase().getSha();
                log.info("Found base branch SHA for PR #{}: {}", prNumber, targetTreeSha);
            }
            GitTreeResponseDto treeDto = githubService.getRepositoryTree(accessToken, owner, repo, targetTreeSha, true);
            log.info("Successfully fetched repository tree context for PR #{}", prNumber);
            return treeDto;
        } catch (Exception e) {
            log.warn(
                    "Failed to fetch repository tree context for PR #{}. Proceeding without structural context. Error: {}",
                    prNumber, e.getMessage());
            return null;
        }
    }

    private <T> T inTransaction(TransactionCallback<T> action) {
        return new TransactionTemplate(transactionManager).execute(action);
    }

    private <T> T inReadOnlyTransaction(TransactionCallback<T> action) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        return template.execute(action);
    }

    /**
     * ai 리뷰 결과 업데이트
     */
    public void updateAiReview(Long repositoryId, Integer prNumber, String aiReview,
            ReviewStatus status) {
        updateAiReview(repositoryId, prNumber, aiReview, status, null);
    }

    public void updateAiReview(Long repositoryId, Integer prNumber, String aiReview,
            ReviewStatus status, String reviewStartedHeadSha) {
        updateAiReview(repositoryId, prNumber, aiReview, status, reviewStartedHeadSha, null);
    }

    public void updateAiReview(Long repositoryId, Integer prNumber, String aiReview,
            ReviewStatus status, String reviewStartedHeadSha, String reviewRunId) {
        updateAiReview(repositoryId, prNumber, aiReview, status, reviewStartedHeadSha, reviewRunId, null);
    }

    /**
     * 리뷰 결과 반영.
     * 코멘트 앵커링용 변경 파일 조회와 GitHub 게시는 PR row 락 밖에서 수행한다.
     * (락 보유 시간 최소화 + DB 커밋 실패 시 GitHub에만 댓글이 남는 상황 방지)
     */
    public void updateAiReview(Long repositoryId, Integer prNumber, String aiReview,
            ReviewStatus status, String reviewStartedHeadSha, String reviewRunId, ReviewContextDto reviewContext) {
        PostingTarget postingTarget = null;
        List<ChangedFileDto> changedFiles = null;
        if (status == ReviewStatus.COMPLETED && !isKnownInactiveRun(repositoryId, prNumber, reviewRunId)) {
            postingTarget = resolvePostingTarget(repositoryId);
            changedFiles = fetchChangedFilesForAnchoring(postingTarget, prNumber);
        }

        PostingTarget finalPostingTarget = postingTarget;
        List<ChangedFileDto> finalChangedFiles = changedFiles;
        PendingGithubPost pendingPost = inTransaction(txStatus -> applyAiReviewResult(repositoryId, prNumber,
                aiReview, status, reviewStartedHeadSha, reviewRunId, reviewContext, finalPostingTarget,
                finalChangedFiles));

        if (pendingPost != null) {
            processAndPostReview(pendingPost);
        }
    }

    private PendingGithubPost applyAiReviewResult(Long repositoryId, Integer prNumber, String aiReview,
            ReviewStatus status, String reviewStartedHeadSha, String reviewRunId, ReviewContextDto reviewContext,
            PostingTarget postingTarget, List<ChangedFileDto> changedFiles) {
        PullRequest pr = findWithLockByRepositoryIdAndPrNumberOrThrow(repositoryId, prNumber);

        if (reviewRunId != null && !reviewRunId.equals(pr.getReviewRunId())) {
            log.info("Ignoring review completion for inactive job. repositoryId={}, pr={}, completedRun={}, "
                            + "activeRun={}, status={}", repositoryId, prNumber, reviewRunId, pr.getReviewRunId(),
                    pr.getStatus());
            return null;
        }

        if (reviewStartedHeadSha != null && pr.getPrState() != PullRequestState.OPEN) {
            pr.markReviewStale(aiReview);
            log.info("Marked review for PR #{} as stale because PR state is {}. reviewedHead={}", prNumber,
                    pr.getPrState(), reviewStartedHeadSha);
            return null;
        }

        if (reviewStartedHeadSha != null && !pr.isReviewForCurrentHead(reviewStartedHeadSha)) {
            if (pr.getReviewStartedHeadSha() != null && !reviewStartedHeadSha.equals(pr.getReviewStartedHeadSha())) {
                log.info("Ignoring stale review completion for PR #{} because a newer review is in progress. "
                        + "completedHead={}, activeReviewHead={}, currentHead={}", prNumber, reviewStartedHeadSha,
                        pr.getReviewStartedHeadSha(), pr.getHeadSha());
                return null;
            }
            pr.markReviewStale(aiReview);
            log.info("Marked stale review for PR #{}. reviewedHead={}, currentHead={}", prNumber,
                    reviewStartedHeadSha, pr.getHeadSha());
            return null;
        }

        if (status == ReviewStatus.COMPLETED) {
            pr.markReviewCompleted(aiReview, reviewStartedHeadSha);
        } else if (status == ReviewStatus.FAILED) {
            pr.markReviewFailed(aiReview, reviewStartedHeadSha);
        } else {
            pr.updateAiReview(aiReview);
            pr.updateStatus(status);
        }

        RepositoryAiSettings settings = repositoryAiSettingsService.getRequired(repositoryId);
        GithubAccount account = settings.getPostingAccount() != null ? settings.getPostingAccount() : pr.getGithubAccount();

        if (status == ReviewStatus.COMPLETED) {
            PendingGithubPost validatedReview = prepareReviewForDisplay(pr, aiReview, reviewContext, postingTarget,
                    changedFiles);

            notificationService.createNotification(
                    account,
                    NotificationType.REVIEW_COMPLETE,
                    pr);

            // GitHub PR 자동 게시는 커밋 후 수행
            if (Boolean.TRUE.equals(settings.getAutoPostToGithub())) {
                if (validatedReview == null) {
                    log.warn("Skipping GitHub auto post for PR #{} because AI review could not be validated",
                            pr.getPrNumber());
                }
                return validatedReview;
            }
        } else if (status == ReviewStatus.FAILED) {
            notificationService.createNotification(
                    account,
                    NotificationType.REVIEW_FAILED,
                    pr);
        }
        return null;
    }

    /**
     * 락 없이 읽어 이미 다른 실행으로 교체된 리뷰인지 확인한다. 확실히 비활성일 때만 true
     * (최종 판단은 applyAiReviewResult의 락 안에서 다시 한다) — 버려질 결과를 위한 GitHub 호출을 줄인다.
     */
    private boolean isKnownInactiveRun(Long repositoryId, Integer prNumber, String reviewRunId) {
        if (reviewRunId == null) {
            return false;
        }
        try {
            Boolean inactive = inReadOnlyTransaction(txStatus -> pullRequestRepository
                    .findByRepositoryIdAndPrNumber(repositoryId, prNumber)
                    .map(pr -> !reviewRunId.equals(pr.getReviewRunId()) || pr.getPrState() != PullRequestState.OPEN)
                    .orElse(false));
            return Boolean.TRUE.equals(inactive);
        } catch (Exception e) {
            return false;
        }
    }

    private PostingTarget resolvePostingTarget(Long repositoryId) {
        try {
            return inReadOnlyTransaction(txStatus -> {
                RepositoryAiSettings settings = repositoryAiSettingsService.getRequired(repositoryId);
                GithubAccount postingAccount = settings != null ? settings.getPostingAccount() : null;
                if (postingAccount == null) {
                    log.warn("Repository settings for repositoryId={} have no posting account", repositoryId);
                    return null;
                }
                String accessToken = tokenEncryptionService.decryptToken(postingAccount.getAccessToken());
                if (accessToken == null) {
                    return null;
                }
                return new PostingTarget(accessToken, settings.getOwner(), settings.getRepositoryName());
            });
        } catch (Exception e) {
            log.warn("Failed to resolve posting account for repositoryId={}: {}", repositoryId, e.getMessage());
            return null;
        }
    }

    private List<ChangedFileDto> fetchChangedFilesForAnchoring(PostingTarget postingTarget, Integer prNumber) {
        if (postingTarget == null) {
            return null;
        }
        try {
            return githubService.getChangedFiles(postingTarget.accessToken(), postingTarget.owner(),
                    postingTarget.repositoryName(), prNumber);
        } catch (Exception e) {
            log.warn("Failed to fetch changed files for anchoring PR #{}: {}", prNumber, e.getMessage());
            return null;
        }
    }

    @Transactional
    public int failStuckInProgressReviews(LocalDateTime cutoff) {
        List<PullRequest> stuckReviews = pullRequestRepository.findByStatusAndUpdatedAtBefore(
                ReviewStatus.IN_PROGRESS, cutoff);

        for (PullRequest pr : stuckReviews) {
            pr.markReviewTimedOut(STUCK_REVIEW_MESSAGE);
            notificationService.createNotification(
                    notificationAccountFor(pr),
                    NotificationType.REVIEW_FAILED,
                    pr);
            log.warn("Marked stuck review as failed. repositoryId={}, pr={}, reviewStartedHead={}",
                    pr.getRepositoryId(), pr.getPrNumber(), pr.getReviewStartedHeadSha());
        }

        return stuckReviews.size();
    }

    private GithubAccount notificationAccountFor(PullRequest pr) {
        try {
            RepositoryAiSettings settings = repositoryAiSettingsService.getRequired(pr.getRepositoryId());
            return settings.getPostingAccount() != null ? settings.getPostingAccount() : pr.getGithubAccount();
        } catch (Exception e) {
            return pr.getGithubAccount();
        }
    }

    private PendingGithubPost prepareReviewForDisplay(PullRequest pr, String aiReview, ReviewContextDto reviewContext,
            PostingTarget postingTarget, List<ChangedFileDto> changedFiles) {
        try {
            if (postingTarget == null || changedFiles == null) {
                log.warn("Skipping review normalization for PR #{}: posting account or changed files unavailable",
                        pr.getPrNumber());
                return null;
            }
            String sanitizedAiReview = sanitizeAiReview(aiReview);
            AiReviewResponseDto aiResponse = objectMapper.readValue(sanitizedAiReview, AiReviewResponseDto.class);

            if (aiResponse == null) {
                log.warn("Parsed AI review response is null for PR #{}", pr.getPrNumber());
                return null;
            }

            if (reviewContext != null) {
                aiResponse = AiReviewResponseDto.builder()
                        .generalReview(aiResponse.getGeneralReview())
                        .comments(aiResponse.getComments())
                        .contextFiles(buildContextFilesMetadata(reviewContext))
                        .build();
            }

            ReviewFindingValidationService.ValidationResult validationResult = reviewFindingValidationService.validate(
                    aiResponse, changedFiles);
            saveEnrichedReviewToDb(pr, validationResult.aiResponse());
            return new PendingGithubPost(postingTarget, pr.getPrNumber(), validationResult.aiResponse(),
                    validationResult.anchoredComments());
        } catch (Exception e) {
            log.warn("Failed to normalize AI review for PR #{}: {}", pr.getPrNumber(), e.getMessage());
            return null;
        }
    }

    private List<AiReviewResponseDto.ContextFileDto> buildContextFilesMetadata(ReviewContextDto reviewContext) {
        if (reviewContext == null) {
            return List.of();
        }
        List<AiReviewResponseDto.ContextFileDto> list = new ArrayList<>();
        if (reviewContext.getChangedFiles() != null) {
            for (ReviewContextDto.ChangedFileContextDto file : reviewContext.getChangedFiles()) {
                String status = "diff only";
                if (file.getContentFetchStatus() == ReviewContextDto.ContentFetchStatus.FETCHED) {
                    status = "diff + content";
                } else if (file.getContentSkipReason() != null) {
                    status = "diff only (" + file.getContentSkipReason() + ")";
                }
                list.add(AiReviewResponseDto.ContextFileDto.builder()
                        .path(file.getFilename())
                        .type("changed")
                        .status(status)
                        .build());
            }
        }
        if (reviewContext.getRelatedFiles() != null) {
            for (ReviewContextDto.RelatedFileContextDto file : reviewContext.getRelatedFiles()) {
                String status = "skipped (fetch failed)";
                if (file.getContentFetchStatus() == ReviewContextDto.ContentFetchStatus.FETCHED) {
                    status = "content read";
                } else if (file.getContentSkipReason() != null) {
                    status = "skipped (" + file.getContentSkipReason() + ")";
                }
                list.add(AiReviewResponseDto.ContextFileDto.builder()
                        .path(file.getPath())
                        .type("related")
                        .status(status)
                        .build());
            }
        }
        return list;
    }

    /**
     * AI 리뷰를 처리하고 GitHub에 게시 (파싱 및 분기 처리)
     */
    private void processAndPostReview(PendingGithubPost post) {
        try {
            if (!post.enrichedComments().isEmpty()) {
                postCommentsToGitHub(post);
            } else {
                postGeneralComment(post, defaultGeneralReview(post.aiResponse().getGeneralReview()));
            }
        } catch (Exception e) {
            log.warn("Failed to process and post review to GitHub PR #{}: {}", post.prNumber(), e.getMessage());
        }
    }

    private boolean isValidReviewComment(ReviewCommentDto comment) {
        return comment != null
                && hasText(comment.getPath())
                && hasText(comment.getCodeSnippet())
                && hasText(comment.getBody());
    }

    private void saveEnrichedReviewToDb(PullRequest pr, AiReviewResponseDto validatedResponse) throws Exception {
        String updatedJson = objectMapper.writeValueAsString(validatedResponse);
        pr.updateAiReview(updatedJson);
    }

    private void postCommentsToGitHub(PendingGithubPost post) {
        AiReviewResponseDto aiResponse = post.aiResponse();
        List<ReviewCommentDto> enrichedComments = post.enrichedComments();
        PostingTarget target = post.target();
        List<GithubApiCommentDto> commentsToPost = enrichedComments.stream()
                .filter(c -> c.getLine() != null && isValidReviewComment(c))
                .map(c -> GithubApiCommentDto.builder()
                        .path(c.getPath())
                        .line(c.getLine())
                        .side("RIGHT")
                        .body(formatReviewForGithub(c.getBody()))
                        .build())
                .toList();

        StringBuilder manualFallback = new StringBuilder();
        boolean inlinePostFailed = false;

        if (!commentsToPost.isEmpty()) {
            GithubReviewRequestDto reviewRequest = GithubReviewRequestDto.builder()
                    .body(formatReviewForGithub(defaultGeneralReview(aiResponse.getGeneralReview())))
                    .event("COMMENT")
                    .comments(commentsToPost)
                    .build();

            try {
                githubService.postPRReview(target.accessToken(), target.owner(), target.repositoryName(),
                        post.prNumber(), reviewRequest);
            } catch (Exception e) {
                log.warn("Failed to post inline review: {}", e.getMessage());
                inlinePostFailed = true;
            }
        }

        List<ReviewCommentDto> fallbackComments = inlinePostFailed
                ? enrichedComments.stream()
                        .filter(c -> c.getLine() != null && isValidReviewComment(c))
                        .toList()
                : List.of();

        if (inlinePostFailed) {
            manualFallback.append("### 인라인 리뷰 게시 실패\n");
            manualFallback.append("GitHub 인라인 리뷰 API 호출에 실패해 코멘트를 일반 댓글로 남깁니다.\n\n");
        }
        appendFallbackComments(manualFallback, fallbackComments);

        if (manualFallback.length() > 0) {
            boolean includeGeneralReview = inlinePostFailed || commentsToPost.isEmpty();
            String fallbackBody = (includeGeneralReview ? defaultGeneralReview(aiResponse.getGeneralReview()) + "\n\n"
                    : "")
                    + "### 추가 코멘트\n"
                    + manualFallback;
            postGeneralComment(post, fallbackBody);
        } else if (commentsToPost.isEmpty()) {
            postGeneralComment(post, defaultGeneralReview(aiResponse.getGeneralReview()));
        }
    }

    private void appendFallbackComments(StringBuilder fallback, List<ReviewCommentDto> comments) {
        comments.stream()
                .filter(this::isValidReviewComment)
                .forEach(c -> fallback.append(String.format("- **%s**: %s\n  - 스니펫: `%s`\n\n",
                        c.getPath(), c.getBody(), c.getCodeSnippet())));
    }

    private String defaultGeneralReview(String generalReview) {
        return hasText(generalReview) ? generalReview : "검토 결과 요약이 없습니다.";
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * AI 응답에서 마크다운 코드 블록 제거
     */
    private String sanitizeAiReview(String aiReview) {
        String sanitized = aiReview.trim();
        if (sanitized.startsWith("```json")) {
            sanitized = sanitized.substring(7);
        } else if (sanitized.startsWith("```")) {
            sanitized = sanitized.substring(3);
        }
        if (sanitized.endsWith("```")) {
            sanitized = sanitized.substring(0, sanitized.length() - 3);
        }
        return sanitized.trim();
    }

    /**
     * 일반 코멘트 게시
     */
    private void postGeneralComment(PendingGithubPost post, String body) {
        String formattedReview = formatReviewForGithub(body);
        PostingTarget target = post.target();
        githubService.postPRComment(target.accessToken(), target.owner(), target.repositoryName(), post.prNumber(),
                formattedReview);
    }

    /**
     * GitHub 댓글용 리뷰 포맷팅
     */
    private String formatReviewForGithub(String aiReview) {
        return "## 🤖 AI Code Review by AISenpai\n\n" + aiReview
                + "\n\n---\n*Powered by [AISenpai](https://aisenpai.dev)*";
    }

    /**
     * ai 리뷰 결과 조회
     */
    @Transactional(readOnly = true)
    public String getAiReview(String owner, String repo, Integer prNumber, String accessToken) {
        Long repositoryId = githubService.getRepositoryId(accessToken, owner, repo);
        PullRequest pr = findByRepositoryIdAndPrNumberOrThrow(repositoryId, prNumber);
        return pr.getAiReview();
    }

    /**
     * PR 관련 액션인지 확인
     */
    private boolean isPrAction(String action) {
        return List.of("opened", "synchronize", "reopened", "closed", "merged").contains(action);
    }

    private PullRequestState resolvePrState(WebhookPayloadDto webhookPayload) {
        String action = webhookPayload.getAction();
        WebhookPayloadDto.PullRequestDto pullRequest = webhookPayload.getPullRequest();

        if ("closed".equals(action)) {
            return Boolean.TRUE.equals(pullRequest.getMerged()) ? PullRequestState.MERGED : PullRequestState.CLOSED;
        }
        if ("merged".equals(action)) {
            return PullRequestState.MERGED;
        }
        if ("closed".equals(pullRequest.getState())) {
            return Boolean.TRUE.equals(pullRequest.getMerged()) ? PullRequestState.MERGED : PullRequestState.CLOSED;
        }
        return PullRequestState.OPEN;
    }

    private String extractHeadSha(WebhookPayloadDto webhookPayload) {
        WebhookPayloadDto.RefDto head = webhookPayload.getPullRequest().getHead();
        return head != null ? head.getSha() : null;
    }

    private String extractBaseSha(WebhookPayloadDto webhookPayload) {
        WebhookPayloadDto.RefDto base = webhookPayload.getPullRequest().getBase();
        return base != null ? base.getSha() : null;
    }

    private String extractHeadSha(PullRequestInfoDto prInfo, String fallback) {
        if (prInfo != null && prInfo.getHead() != null && prInfo.getHead().getSha() != null) {
            return prInfo.getHead().getSha();
        }
        return fallback;
    }

    private String extractBaseSha(PullRequestInfoDto prInfo, String fallback) {
        if (prInfo != null && prInfo.getBase() != null && prInfo.getBase().getSha() != null) {
            return prInfo.getBase().getSha();
        }
        return fallback;
    }

    private PullRequestState resolvePrState(PullRequestInfoDto prInfo, PullRequestState fallback) {
        if (prInfo == null || prInfo.getState() == null) {
            return fallback != null ? fallback : PullRequestState.OPEN;
        }
        if ("closed".equals(prInfo.getState())) {
            return Boolean.TRUE.equals(prInfo.getMerged()) ? PullRequestState.MERGED : PullRequestState.CLOSED;
        }
        return PullRequestState.OPEN;
    }

    /**
     * PR 정보를 데이터베이스에 저장
     */
    private void savePullRequest(WebhookPayloadDto webhookPayload) {
        Long repoId = webhookPayload.getRepository().getId();
        String repoName = webhookPayload.getRepository().getName();
        String owner = webhookPayload.getRepository().getOwner().getLogin();
        Integer prNumber = webhookPayload.getPullRequest().getNumber();
        String action = webhookPayload.getAction();
        String title = webhookPayload.getPullRequest().getTitle();
        PullRequestState prState = resolvePrState(webhookPayload);
        String headSha = extractHeadSha(webhookPayload);
        String baseSha = extractBaseSha(webhookPayload);

        PullRequest existingPr = pullRequestRepository
                .findWithLockByRepositoryIdAndPrNumber(repoId, prNumber)
                .orElse(null);

        if (existingPr != null) {
            updateExistingPullRequest(existingPr, action, prState, headSha, baseSha);
        } else {
            createNewPullRequest(repoId, repoName, owner, prNumber, action, title, prState, headSha, baseSha);
        }

        repositoryAiSettingsService.getOrCreatePlaceholder(repoId, owner, repoName);
        repositoryCacheService.evictAllAfterCommit();

        if (prState == PullRequestState.MERGED && webhookPayload.getPullRequest() != null) {
            String baseRef = webhookPayload.getPullRequest().getBase() != null ? webhookPayload.getPullRequest().getBase().getRef() : null;
            String defaultBranchName = webhookPayload.getRepository() != null ? webhookPayload.getRepository().getDefaultBranch() : null;
            if (baseRef != null && baseRef.equals(defaultBranchName)) {
                String mergeCommitSha = webhookPayload.getPullRequest().getMergeCommitSha();
                if (mergeCommitSha != null) {
                    codeGraphIndexService.submitIndexingTask(repoId, "refs/heads/" + defaultBranchName, mergeCommitSha, true);
                }
            }
        }
    }

    /**
     * 기존 PR 업데이트
     */
    private void updateExistingPullRequest(PullRequest existingPr, String action, PullRequestState prState,
            String headSha, String baseSha) {
        ReviewStatus currentStatus = existingPr.getStatus();
        String nextHeadSha = headSha != null ? headSha : existingPr.getHeadSha();
        String nextBaseSha = baseSha != null ? baseSha : existingPr.getBaseSha();

        if (prState == PullRequestState.OPEN && "synchronize".equals(action)) {
            if (currentStatus == ReviewStatus.IN_PROGRESS) {
                existingPr.updateStatus(ReviewStatus.STALE);
            } else if (currentStatus == ReviewStatus.COMPLETED || currentStatus == ReviewStatus.FAILED
                    || currentStatus == ReviewStatus.STALE) {
                existingPr.updateStatus(ReviewStatus.NEW_CHANGES);
            }
        } else if (prState != PullRequestState.OPEN && currentStatus == ReviewStatus.IN_PROGRESS) {
            existingPr.updateStatus(ReviewStatus.STALE);
        }

        existingPr.updatePullRequestSnapshot(action, prState, nextHeadSha, nextBaseSha);
        pullRequestRepository.save(existingPr);
    }

    /**
     * 사용자 입력 패턴을 Glob 패턴으로 변환 (gitignore 스타일 지원)
     */
    private String convertUserPatternToGlob(String pattern) {
        pattern = pattern.trim();
        boolean isDirectory = pattern.endsWith("/");
        if (isDirectory) {
            pattern = pattern.substring(0, pattern.length() - 1);
        }

        boolean isRooted = pattern.startsWith("/");
        if (isRooted) {
            pattern = pattern.substring(1);
        }

        boolean hasSlash = pattern.contains("/");

        StringBuilder glob = new StringBuilder();

        if (!isRooted && !hasSlash) {
            glob.append("{**/,}");
        }

        glob.append(pattern);

        if (isDirectory) {
            glob.append("/**");
        } else {
            glob.append("{,/**}");
        }

        return glob.toString();
    }

    /**
     * 새 PR 생성
     */
    private void createNewPullRequest(Long repoId, String repoName, String owner, Integer prNumber, String action,
            String title, PullRequestState prState, String headSha, String baseSha) {
        RepositoryAiSettings settings = repositoryAiSettingsService.getRequired(repoId);
        GithubAccount githubAccount = settings.getPostingAccount();
        if (githubAccount == null) {
            throw new WebhookProcessingEx("Repository posting account is not configured");
        }

        PullRequest newPr = PullRequest.builder()
                .repositoryId(repoId)
                .repositoryName(repoName)
                .githubAccount(githubAccount)
                .prNumber(prNumber)
                .action(action)
                .title(title)
                .status(ReviewStatus.PENDING)
                .prState(prState)
                .headSha(headSha)
                .baseSha(baseSha)
                .build();

        pullRequestRepository.save(newPr);

        notificationService.createNotification(
                githubAccount,
                NotificationType.NEW_PR,
                newPr);

        if (Boolean.TRUE.equals(settings.getAutoReviewEnabled())) {
            // 웹훅 응답(GitHub 10초 제한)을 지연시키지 않도록 커밋 후 비동기로 실행
            eventPublisher.publishEvent(new AutoReviewRequestedEvent(repoId, prNumber));
        }
    }
}
