package com.seojs.aisenpai_backend.pullrequest.dto;

/**
 * 새 PR 웹훅 수신 시 자동 리뷰를 요청하는 이벤트.
 * 웹훅 트랜잭션이 커밋된 뒤 비동기로 처리되어 웹훅 응답을 지연시키지 않는다.
 */
public record AutoReviewRequestedEvent(Long repositoryId, Integer prNumber) {
}
