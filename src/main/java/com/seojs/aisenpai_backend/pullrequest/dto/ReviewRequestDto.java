package com.seojs.aisenpai_backend.pullrequest.dto;

import com.seojs.aisenpai_backend.github.dto.ChangedFileDto;
import lombok.Builder;
import lombok.Getter;

import java.util.List;

/**
 * AI 리뷰 비동기 작업 요청 이벤트.
 * 비밀값(OpenAI 키, GitHub 토큰)은 암호화된 상태로만 담는다.
 */
@Getter
@Builder
public class ReviewRequestDto {
    private final Long repositoryId;
    private final Integer prNumber;
    private final List<ChangedFileDto> changedFiles;
    private final String model;
    private final String systemPrompt;
    private final String encryptedOpenAiKey;
    /** 리뷰 도구(fetchFileContent 등)가 GitHub API 호출에 사용할 토큰 (암호화) */
    private final String encryptedGithubToken;
    /** 리뷰 도구가 읽으면 안 되는 경로 패턴 (저장소 ignore 설정) */
    private final List<String> ignorePatterns;
    private final String repositoryTree;
    private final String reviewStartedHeadSha;
    private final String reviewRunId;
    private final ReviewContextDto reviewContext;
}
