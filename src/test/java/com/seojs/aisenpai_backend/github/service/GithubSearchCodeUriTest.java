package com.seojs.aisenpai_backend.github.service;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GithubSearchCodeUriTest {

    @Test
    void searchCode_QueryWithBraces_IsEncodedNotExpandedAsUriTemplate() {
        AtomicReference<URI> requested = new AtomicReference<>();
        WebClient.Builder builder = WebClient.builder().exchangeFunction(request -> {
            requested.set(request.url());
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header("Content-Type", "application/json")
                    .body("{\"total_count\":0,\"items\":[]}")
                    .build());
        });
        GithubService githubService = new GithubService(builder, null, null, null, null, null, null, Runnable::run, null);

        githubService.searchCode("token", "owner", "repo", "getValue({key}) ${app.url}");

        String rawQuery = requested.get().getRawQuery();
        assertEquals("q=getValue({key}) ${app.url} repo:owner/repo",
                URLDecoder.decode(rawQuery, StandardCharsets.UTF_8));
    }
}
