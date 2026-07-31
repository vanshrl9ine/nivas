package com.nivas.assistant;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.assistant.dto.AssistantDtos.AssistantRequest;
import com.nivas.assistant.dto.AssistantDtos.AssistantResponse;
import com.nivas.common.ratelimit.RateLimiter;
import com.nivas.common.ratelimit.RateLimitSubject;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

/**
 * Search by describing what you want.
 *
 * <p>Public, like search itself — asking for a home should not require an
 * account. Rate limited on the same bucket as search, because it does strictly
 * more work per call than a plain query.
 */
@RestController
@RequestMapping("/api/v1/assistant")
@Tag(name = "Assistant", description = "Natural-language property search")
public class AssistantController {

    private final PropertyAssistantService assistant;
    private final RateLimiter rateLimiter;

    public AssistantController(PropertyAssistantService assistant, RateLimiter rateLimiter) {
        this.assistant = assistant;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/search")
    @Operation(summary = "Describe what you are looking for and get filters plus results")
    public AssistantResponse search(@Valid @RequestBody AssistantRequest request,
            @CurrentUser AppUserPrincipal principal,
            HttpServletRequest httpRequest) {

        // Same bucket as search: this does strictly more work per call, so it
        // must not be a way around the search limit.
        rateLimiter.consume("search", RateLimitSubject.of(principal, httpRequest), 1,
                java.time.Duration.ofMinutes(1));

        return assistant.answer(request.message(), request.conversationId());
    }

    @DeleteMapping("/conversation")
    @Operation(summary = "Forget a conversation so the next message starts fresh")
    public ResponseEntity<Void> reset(@RequestParam String conversationId) {
        assistant.reset(conversationId);
        return ResponseEntity.noContent().build();
    }
}
