package com.seojs.aisenpai_backend.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import com.seojs.aisenpai_backend.exception.GithubRateLimitEx;

@Configuration
public class WebClientConfig {

    @Bean
    public WebClient.Builder webClientBuilder() {
        return WebClient.builder()
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(10 * 1024 * 1024)) // 10MB
                .filter((request, next) -> next.exchange(request)
                        .flatMap(response -> {
                            if (isRateLimited(response)) {
                                // 응답 본문을 해제하지 않으면 커넥션이 풀로 반환되지 않는다
                                return response.releaseBody()
                                        .then(Mono.error(new GithubRateLimitEx("GitHub API rate limit exceeded.")));
                            }
                            return Mono.just(response);
                        }));
    }

    /**
     * GitHub는 한도 소진 시 403 또는 429와 함께 X-RateLimit-Remaining: 0을 보낸다.
     * 남은 횟수가 0인 "성공" 응답(마지막 허용 요청)은 정상 처리해야 하므로 상태 코드도 함께 확인한다.
     */
    static boolean isRateLimited(ClientResponse response) {
        int status = response.statusCode().value();
        if (status != 403 && status != 429) {
            return false;
        }
        String remaining = response.headers().asHttpHeaders().getFirst("X-RateLimit-Remaining");
        return "0".equals(remaining != null ? remaining.trim() : null);
    }
}
