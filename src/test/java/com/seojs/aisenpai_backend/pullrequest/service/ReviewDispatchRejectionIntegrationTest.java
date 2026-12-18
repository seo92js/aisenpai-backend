package com.seojs.aisenpai_backend.pullrequest.service;

import com.seojs.aisenpai_backend.github.entity.GithubAccount;
import com.seojs.aisenpai_backend.github.entity.RepositoryAiSettings;
import com.seojs.aisenpai_backend.github.repository.GithubAccountRepository;
import com.seojs.aisenpai_backend.github.repository.RepositoryAiSettingsRepository;
import com.seojs.aisenpai_backend.pullrequest.dto.ReviewRequestDto;
import com.seojs.aisenpai_backend.pullrequest.entity.PullRequest;
import com.seojs.aisenpai_backend.pullrequest.repository.PullRequestRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 리뷰 실행기가 포화되어 작업이 거부되면, 커밋된 IN_PROGRESS 상태가 실제 DB에서 FAILED로 정리되는지 검증한다.
 * (AFTER_COMMIT 리스너는 Spring의 afterCompletion 단계에서 실행되므로 새 트랜잭션으로 써야 반영된다)
 */
@SpringBootTest(properties = "spring.main.allow-bean-definition-overriding=true")
class ReviewDispatchRejectionIntegrationTest {

    @TestConfiguration
    static class RejectingExecutorConfig {
        @Bean(name = "reviewExecutor")
        @Primary
        Executor reviewExecutor() {
            return task -> {
                throw new TaskRejectedException("queue full");
            };
        }
    }

    @Autowired private ApplicationEventPublisher eventPublisher;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private PullRequestRepository pullRequestRepository;
    @Autowired private GithubAccountRepository githubAccountRepository;
    @Autowired private RepositoryAiSettingsRepository repositoryAiSettingsRepository;

    @Test
    void rejectedReviewDispatch_RevertsInProgressToFailed() {
        Long repositoryId = 987_654L;
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        Long prId = tx.execute(status -> {
            GithubAccount account = githubAccountRepository.save(GithubAccount.builder()
                    .loginId("dispatch-test-user").accessToken("enc").webhookSecret("s").build());
            repositoryAiSettingsRepository.save(RepositoryAiSettings.builder()
                    .repositoryId(repositoryId).owner("o").repositoryName("r").webhookSecret("s")
                    .webhookRegisteredBy(account).postingAccount(account).build());
            return pullRequestRepository.save(PullRequest.builder()
                    .repositoryId(repositoryId).repositoryName("r").githubAccount(account).prNumber(1)
                    .action("opened").status(PullRequest.ReviewStatus.PENDING).headSha("head").baseSha("base")
                    .build()).getId();
        });

        // 리뷰 시작 트랜잭션: IN_PROGRESS 전이 + 이벤트 발행 (커밋 후 실행기 제출 → 거부)
        tx.executeWithoutResult(status -> {
            PullRequest pr = pullRequestRepository.findById(prId).orElseThrow();
            pr.markReviewStarted("head", "run-x");
            eventPublisher.publishEvent(ReviewRequestDto.builder()
                    .repositoryId(repositoryId).prNumber(1).changedFiles(List.of())
                    .reviewStartedHeadSha("head").reviewRunId("run-x").build());
        });

        PullRequest reloaded = pullRequestRepository.findById(prId).orElseThrow();
        assertEquals(PullRequest.ReviewStatus.FAILED, reloaded.getStatus());
        assertNull(reloaded.getReviewRunId());
    }
}
