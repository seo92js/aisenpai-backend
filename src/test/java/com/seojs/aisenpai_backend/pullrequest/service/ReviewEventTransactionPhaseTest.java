package com.seojs.aisenpai_backend.pullrequest.service;

import com.seojs.aisenpai_backend.pullrequest.dto.AutoReviewRequestedEvent;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.mockito.Mockito.after;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * 리뷰 이벤트가 트랜잭션 커밋 이후에만(그리고 롤백 시에는 실행되지 않도록) 처리되는지 실제 컨텍스트로 검증한다.
 */
@SpringBootTest
class ReviewEventTransactionPhaseTest {

    @MockitoBean
    private PullRequestService pullRequestService;

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void autoReviewEvent_RunsOnlyAfterCommit() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            eventPublisher.publishEvent(new AutoReviewRequestedEvent(1L, 7));
            verify(pullRequestService, after(300).never()).runAutoReview(1L, 7);
        });

        verify(pullRequestService, timeout(3000)).runAutoReview(1L, 7);
    }

    @Test
    void autoReviewEvent_IsDiscardedOnRollback() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            eventPublisher.publishEvent(new AutoReviewRequestedEvent(2L, 8));
            status.setRollbackOnly();
        });

        verify(pullRequestService, after(500).never()).runAutoReview(2L, 8);
    }
}
