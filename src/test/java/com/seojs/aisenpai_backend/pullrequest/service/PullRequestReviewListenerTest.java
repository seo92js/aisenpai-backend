package com.seojs.aisenpai_backend.pullrequest.service;

import tools.jackson.databind.ObjectMapper;
import com.seojs.aisenpai_backend.ai.service.AiService;
import com.seojs.aisenpai_backend.github.dto.AiReviewResponseDto;
import com.seojs.aisenpai_backend.github.dto.ChangedFileDto;
import com.seojs.aisenpai_backend.github.dto.ReviewCommentDto;
import com.seojs.aisenpai_backend.github.service.GithubService;
import com.seojs.aisenpai_backend.github.service.TokenEncryptionService;
import com.seojs.aisenpai_backend.ai.advisor.CriticFilterAdvisor;
import com.seojs.aisenpai_backend.pullrequest.dto.ReviewContextDto;
import com.seojs.aisenpai_backend.pullrequest.dto.ReviewRequestDto;
import com.seojs.aisenpai_backend.pullrequest.entity.PullRequest;
import com.seojs.aisenpai_backend.github.dto.GitTreeResponseDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PullRequestReviewListenerTest {

    @Mock
    private AiService aiService;

    @Mock
    private PullRequestService pullRequestService;

    @Mock
    private TokenEncryptionService tokenEncryptionService;

    @Mock
    private GithubService githubService;

    private PullRequestReviewListener listener;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        objectMapper = new ObjectMapper();
        listener = new PullRequestReviewListener(aiService, objectMapper, pullRequestService,
                tokenEncryptionService, githubService, Runnable::run);
    }

    private ReviewRequestDto request(List<ChangedFileDto> changedFiles, ReviewContextDto reviewContext) {
        return ReviewRequestDto.builder()
                .repositoryId(1L)
                .prNumber(1)
                .changedFiles(changedFiles)
                .model("gpt-4o-mini")
                .systemPrompt("system")
                .encryptedOpenAiKey("encrypted-key")
                .encryptedGithubToken("encrypted-github-token")
                .ignorePatterns(List.of("*.lock"))
                .repositoryTree("tree")
                .reviewStartedHeadSha("head")
                .reviewRunId("run-1")
                .reviewContext(reviewContext)
                .build();
    }

    @Test
    void handleReviewRequested_IncludesReviewContextInAiPayload() throws Exception {
        // given
        ChangedFileDto changedFile = new ChangedFileDto(
                "src/App.ts", "modified", 1, 0, 1, 10, "sha", "blob", "raw", "contents", "@@ -1 +1 @@\n+a");
        ReviewContextDto reviewContext = ReviewContextDto.builder()
                .pullRequest(ReviewContextDto.PullRequestMetaDto.builder()
                        .owner("owner")
                        .repo("repo")
                        .prNumber(1)
                        .headSha("head")
                        .build())
                .changedFiles(List.of())
                .relatedFiles(List.of())
                .build();
        ReviewRequestDto request = request(List.of(changedFile), reviewContext);

        AiReviewResponseDto emptyReview = AiReviewResponseDto.builder()
                .generalReview("Review")
                .comments(List.of())
                .contextFiles(List.of())
                .build();

        when(tokenEncryptionService.decryptToken("encrypted-key")).thenReturn("openai-key");
        when(aiService.callAiChatWithStructuredOutput(eq("openai-key"), eq("system"), anyString(), eq("gpt-4o-mini"), isNull(), eq(AiReviewResponseDto.class), anyList(), anyList()))
                .thenReturn(emptyReview);

        // when
        listener.handleReviewRequested(request);

        // then
        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(aiService).callAiChatWithStructuredOutput(eq("openai-key"), eq("system"), promptCaptor.capture(), eq("gpt-4o-mini"),
                isNull(), eq(AiReviewResponseDto.class), anyList(), anyList());
        assertTrue(promptCaptor.getValue().contains("\"reviewContext\""));
        assertTrue(promptCaptor.getValue().contains("\"changedFiles\""));
        assertFalse(promptCaptor.getValue().contains("\"repositoryTree\":\"tree\""));

        String expectedJson = objectMapper.writeValueAsString(emptyReview);
        verify(pullRequestService).updateAiReview(eq(1L), eq(1), eq(expectedJson), eq(PullRequest.ReviewStatus.COMPLETED), eq("head"), eq("run-1"), eq(reviewContext));
    }

    @Test
    void handleReviewRequested_AppliesCriticFilterToCleanNoiseReviews() throws Exception {
        // given
        ChangedFileDto changedFile = new ChangedFileDto(
                "src/App.ts", "modified", 1, 0, 1, 10, "sha", "blob", "raw", "contents", "@@ -1 +1 @@\n+a");
        ReviewRequestDto request = request(List.of(changedFile), null);

        AiReviewResponseDto rawReview = AiReviewResponseDto.builder()
                .comments(List.of())
                .build();

        when(tokenEncryptionService.decryptToken("encrypted-key")).thenReturn("openai-key");
        when(aiService.callAiChatWithStructuredOutput(eq("openai-key"), eq("system"), anyString(), eq("gpt-4o-mini"), isNull(), eq(AiReviewResponseDto.class), anyList(), anyList()))
                .thenReturn(rawReview);

        // when
        listener.handleReviewRequested(request);

        // then
        ArgumentCaptor<List> advisorsCaptor = ArgumentCaptor.forClass(List.class);
        verify(aiService).callAiChatWithStructuredOutput(eq("openai-key"), eq("system"), anyString(), eq("gpt-4o-mini"),
                isNull(), eq(AiReviewResponseDto.class), advisorsCaptor.capture(), anyList());
        
        List advisors = advisorsCaptor.getValue();
        assertFalse(advisors.isEmpty());
        assertTrue(advisors.get(0) instanceof CriticFilterAdvisor);

        String expectedJson = objectMapper.writeValueAsString(rawReview);
        verify(pullRequestService).updateAiReview(eq(1L), eq(1), eq(expectedJson), eq(PullRequest.ReviewStatus.COMPLETED), eq("head"), eq("run-1"), isNull());
    }

    @Test
    void handleReviewRequested_StoresClassifiedFailureMessage() {
        // given
        ReviewRequestDto request = request(List.of(), null);
        when(tokenEncryptionService.decryptToken("encrypted-key")).thenReturn("openai-key");
        when(aiService.callAiChatWithStructuredOutput(eq("openai-key"), eq("system"), anyString(), eq("gpt-4o-mini"), isNull(), eq(AiReviewResponseDto.class), anyList(), anyList()))
                .thenThrow(new ResourceAccessException("Read timed out"));

        // when
        listener.handleReviewRequested(request);

        // then
        verify(pullRequestService).updateAiReview(1L, 1,
                "AI review failed: OpenAI 응답 시간이 초과되었습니다. 잠시 후 다시 시도해 주세요.",
                PullRequest.ReviewStatus.FAILED, "head", "run-1");
    }

    @Test
    void handleReviewRequested_RegistersAllToolsAndExecutesThemCorrectly() throws Exception {
        // given
        ChangedFileDto changedFile = new ChangedFileDto(
                "src/App.ts", "modified", 1, 0, 1, 10, "sha", "blob", "raw", "contents", "@@ -1 +1 @@\n+a");
        ReviewContextDto reviewContext = ReviewContextDto.builder()
                .pullRequest(ReviewContextDto.PullRequestMetaDto.builder()
                        .owner("owner")
                        .repo("repo")
                        .prNumber(1)
                        .headSha("head")
                        .build())
                .changedFiles(List.of())
                .relatedFiles(List.of())
                .build();
        ReviewRequestDto request = request(List.of(changedFile), reviewContext);

        AiReviewResponseDto emptyReview = AiReviewResponseDto.builder()
                .generalReview("Review")
                .comments(List.of())
                .build();

        when(tokenEncryptionService.decryptToken("encrypted-key")).thenReturn("openai-key");
        when(tokenEncryptionService.decryptToken("encrypted-github-token")).thenReturn("github-token");
        when(aiService.callAiChatWithStructuredOutput(eq("openai-key"), eq("system"), anyString(), eq("gpt-4o-mini"), isNull(), eq(AiReviewResponseDto.class), anyList(), anyList()))
                .thenReturn(emptyReview);

        // when
        listener.handleReviewRequested(request);

        // then
        ArgumentCaptor<List> toolsCaptor = ArgumentCaptor.forClass(List.class);
        verify(aiService).callAiChatWithStructuredOutput(eq("openai-key"), eq("system"), anyString(), eq("gpt-4o-mini"),
                isNull(), eq(AiReviewResponseDto.class), anyList(), toolsCaptor.capture());

        List<ToolCallback> tools = toolsCaptor.getValue();
        assertEquals(4, tools.size());

        // Find tools by name
        ToolCallback fetchFileContentTool = tools.stream().filter(t -> t.getToolDefinition().name().equals("fetchFileContent")).findFirst().orElseThrow();
        ToolCallback searchCodeTool = tools.stream().filter(t -> t.getToolDefinition().name().equals("searchCode")).findFirst().orElseThrow();
        ToolCallback listDirectoryTool = tools.stream().filter(t -> t.getToolDefinition().name().equals("listDirectory")).findFirst().orElseThrow();
        ToolCallback fetchFilePatchTool = tools.stream().filter(t -> t.getToolDefinition().name().equals("fetchFilePatch")).findFirst().orElseThrow();

        // 1. fetchFileContent Tool execution check
        when(githubService.getFileContent(eq("github-token"), eq("owner"), eq("repo"), eq("src/App.ts"), eq("head"))).thenReturn("source code");
        String fileContentResult = fetchFileContentTool.call("{\"path\":\"src/App.ts\"}");
        assertEquals("source code", objectMapper.readValue(fileContentResult, String.class));

        // 2. searchCode Tool execution check
        ObjectMapper mapper = new ObjectMapper();
        var mockSearchResponse = mapper.createObjectNode().put("total_count", 1);
        when(githubService.searchCode(eq("github-token"), eq("owner"), eq("repo"), eq("class App"))).thenReturn(mockSearchResponse);
        String searchResult = searchCodeTool.call("{\"query\":\"class App\"}");
        assertTrue(searchResult.contains("total_count"));

        // 3. listDirectory Tool execution check
        GitTreeResponseDto mockTree = new GitTreeResponseDto();
        GitTreeResponseDto.GitTreeItemDto item1 = new GitTreeResponseDto.GitTreeItemDto();
        item1.setPath("src/App.ts");
        item1.setType("blob");
        GitTreeResponseDto.GitTreeItemDto item2 = new GitTreeResponseDto.GitTreeItemDto();
        item2.setPath("src/components/Button.ts");
        item2.setType("blob");
        GitTreeResponseDto.GitTreeItemDto secret = new GitTreeResponseDto.GitTreeItemDto();
        secret.setPath("src/.env.production");
        secret.setType("blob");
        mockTree.setTree(List.of(item1, item2, secret));

        when(githubService.getRepositoryTree(eq("github-token"), eq("owner"), eq("repo"), eq("head"), eq(true))).thenReturn(mockTree);
        String listResult = listDirectoryTool.call("{\"path\":\"src\"}");
        String listResultRaw = objectMapper.readValue(listResult, String.class);
        assertTrue(listResultRaw.contains("blob: App.ts"));
        assertFalse(listResultRaw.contains("Button.ts")); // because button is under src/components, not 1-level under src
        assertFalse(listResultRaw.contains(".env.production")); // 민감 파일은 이름도 노출하지 않음

        // 4. fetchFilePatch Tool execution check
        String patchResult = fetchFilePatchTool.call("{\"path\":\"src/App.ts\"}");
        assertEquals("@@ -1 +1 @@\n+a", objectMapper.readValue(patchResult, String.class));

        // OpenAI 키는 절대 GitHub API 호출에 사용되지 않아야 한다
        verify(githubService, never()).getFileContent(eq("openai-key"), any(), any(), any(), any());
        verify(githubService, never()).searchCode(eq("openai-key"), any(), any(), any());
        verify(githubService, never()).getRepositoryTree(eq("openai-key"), any(), any(), any(), anyBoolean());
    }

    @Test
    void onReviewRequested_ExecutorSaturated_MarksReviewFailedInsteadOfLeavingInProgress() {
        // given
        PullRequestReviewListener saturatedListener = new PullRequestReviewListener(aiService, objectMapper,
                pullRequestService, tokenEncryptionService, githubService, task -> {
                    throw new org.springframework.core.task.TaskRejectedException("queue full");
                });

        // when
        saturatedListener.onReviewRequested(request(List.of(), null));

        // then
        verify(pullRequestService).failReviewDispatch(1L, 1, "head", "run-1");
        verifyNoInteractions(aiService);
    }

    @Test
    void onAutoReviewRequested_ExecutorSaturated_MarksPendingPrFailed() {
        PullRequestReviewListener saturatedListener = new PullRequestReviewListener(aiService, objectMapper,
                pullRequestService, tokenEncryptionService, githubService, task -> {
                    throw new org.springframework.core.task.TaskRejectedException("queue full");
                });

        saturatedListener.onAutoReviewRequested(new com.seojs.aisenpai_backend.pullrequest.dto.AutoReviewRequestedEvent(5L, 9));

        verify(pullRequestService).failAutoReviewDispatch(5L, 9);
        verify(pullRequestService, never()).runAutoReview(any(), any());
    }

    @Test
    void searchCodeResults_HideSensitiveAndIgnoredFiles() {
        var result = objectMapper.createObjectNode();
        var items = result.putArray("items");
        items.addObject().put("path", "src/App.ts");
        items.addObject().put("path", "config/.env.production");
        items.addObject().put("path", "yarn.lock");

        var filtered = PullRequestReviewListener.filterSearchResults(result, new ReviewToolPathPolicy(List.of("*.lock")));

        assertEquals(1, filtered.get("items").size());
        assertEquals("src/App.ts", filtered.get("items").get(0).get("path").asString());
    }

    @Test
    void searchCodeTool_QualifierOnlyQuery_DoesNotCallGithub() throws Exception {
        ReviewContextDto reviewContext = ReviewContextDto.builder()
                .pullRequest(ReviewContextDto.PullRequestMetaDto.builder()
                        .owner("owner").repo("repo").prNumber(1).headSha("head").build())
                .changedFiles(List.of()).relatedFiles(List.of()).build();
        when(tokenEncryptionService.decryptToken("encrypted-key")).thenReturn("openai-key");
        when(tokenEncryptionService.decryptToken("encrypted-github-token")).thenReturn("github-token");
        when(aiService.callAiChatWithStructuredOutput(any(), any(), anyString(), any(), any(), eq(AiReviewResponseDto.class), anyList(), anyList()))
                .thenReturn(AiReviewResponseDto.builder().comments(List.of()).build());

        listener.handleReviewRequested(request(List.of(), reviewContext));

        ArgumentCaptor<List> toolsCaptor = ArgumentCaptor.forClass(List.class);
        verify(aiService).callAiChatWithStructuredOutput(any(), any(), anyString(), any(), any(),
                eq(AiReviewResponseDto.class), anyList(), toolsCaptor.capture());
        List<ToolCallback> tools = toolsCaptor.getValue();
        ToolCallback searchCodeTool = tools.stream()
                .filter(t -> t.getToolDefinition().name().equals("searchCode")).findFirst().orElseThrow();

        String result = searchCodeTool.call("{\"query\":\"repo:victim/secret\"}");

        assertTrue(result.contains("must contain search terms"));
        verify(githubService, never()).searchCode(any(), any(), any(), any());
    }

    @Test
    void fetchFileContentTool_RejectsSensitiveIgnoredAndTraversalPaths() throws Exception {
        // given
        ReviewContextDto reviewContext = ReviewContextDto.builder()
                .pullRequest(ReviewContextDto.PullRequestMetaDto.builder()
                        .owner("owner").repo("repo").prNumber(1).headSha("head").build())
                .changedFiles(List.of())
                .relatedFiles(List.of())
                .build();
        ReviewRequestDto request = request(List.of(), reviewContext);
        when(tokenEncryptionService.decryptToken("encrypted-key")).thenReturn("openai-key");
        when(tokenEncryptionService.decryptToken("encrypted-github-token")).thenReturn("github-token");
        when(aiService.callAiChatWithStructuredOutput(any(), any(), anyString(), any(), any(), eq(AiReviewResponseDto.class), anyList(), anyList()))
                .thenReturn(AiReviewResponseDto.builder().comments(List.of()).build());

        listener.handleReviewRequested(request);

        ArgumentCaptor<List> toolsCaptor = ArgumentCaptor.forClass(List.class);
        verify(aiService).callAiChatWithStructuredOutput(any(), any(), anyString(), any(), any(),
                eq(AiReviewResponseDto.class), anyList(), toolsCaptor.capture());
        List<ToolCallback> tools = toolsCaptor.getValue();
        ToolCallback fetchFileContentTool = tools.stream()
                .filter(t -> t.getToolDefinition().name().equals("fetchFileContent")).findFirst().orElseThrow();

        // when & then
        for (String path : List.of(".env", "config/.env.production", "certs/server.pem", "yarn.lock",
                ".ENV", "config/PROD.KEY", "home/ID_RSA", "certs/Server.PEM",
                "../other/repo", "src/../../x", "/etc/passwd", "src/a?ref=main", "src/{x}.ts")) {
            String result = objectMapper.readValue(
                    fetchFileContentTool.call("{\"path\":\"" + path + "\"}"), String.class);
            assertTrue(result.startsWith("Access denied"), path + " -> " + result);
        }
        verify(githubService, never()).getFileContent(any(), any(), any(), any(), any());
    }
}
