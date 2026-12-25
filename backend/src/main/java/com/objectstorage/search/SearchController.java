package com.objectstorage.search;

import com.objectstorage.common.exception.RateLimitExceededException;
import com.objectstorage.identity.AuthenticatedUser;
import com.objectstorage.identity.RateLimiter;
import com.objectstorage.search.SearchModels.SearchRequest;
import com.objectstorage.search.SearchModels.SearchResponse;
import com.objectstorage.search.SearchModels.SearchSuggestResponse;
import com.objectstorage.search.SearchModels.SuggestRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Objects;

/**
 * Privacy-preserving authenticated global search REST endpoints.
 * Uses POST JSON bodies so sensitive filenames and queries never appear in URLs,
 * browser history, Referer headers, or HTTP access logs.
 */
@RestController
@RequestMapping("/api/v1/search")
class SearchController {

    private static final Duration RATE_WINDOW = Duration.ofMinutes(1);
    private static final int FULL_SEARCH_MAX_PER_MIN = 60;
    private static final int SUGGEST_MAX_PER_MIN = 120;

    private final SearchService searchService;
    private final RateLimiter rateLimiter;

    SearchController(SearchService searchService, RateLimiter rateLimiter) {
        this.searchService = Objects.requireNonNull(searchService);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
    }

    @PostMapping
    ResponseEntity<SearchResponse> search(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestBody(required = false) SearchRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        var decision = rateLimiter.tryConsumeTokenBucket(
                "search:full:user:" + principal.userId(), FULL_SEARCH_MAX_PER_MIN, RATE_WINDOW);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }
        SearchResponse response = searchService.search(principal.userId(), request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(response);
    }

    @PostMapping("/suggest")
    ResponseEntity<SearchSuggestResponse> suggest(
            @AuthenticationPrincipal AuthenticatedUser principal,
            @RequestBody(required = false) SuggestRequest request) {
        Objects.requireNonNull(principal, "Authenticated principal is required");
        var decision = rateLimiter.tryConsumeTokenBucket(
                "search:suggest:user:" + principal.userId(), SUGGEST_MAX_PER_MIN, RATE_WINDOW);
        if (!decision.allowed()) {
            throw new RateLimitExceededException(decision.retryAfterSeconds());
        }
        SearchSuggestResponse response = searchService.suggest(principal.userId(), request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body(response);
    }
}
