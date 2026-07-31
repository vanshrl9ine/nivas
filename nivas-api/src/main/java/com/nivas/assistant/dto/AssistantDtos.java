package com.nivas.assistant.dto;

import java.util.List;

import com.nivas.search.dto.SearchDtos.SearchRequest;
import com.nivas.search.dto.SearchDtos.SearchResponse;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class AssistantDtos {

    private AssistantDtos() {
    }

    public record AssistantRequest(
            @NotBlank @Size(max = 400) String message,

            /**
             * Continues a conversation. Omit to start fresh.
             *
             * <p>Opaque to the client — it is a Redis key, not something to
             * construct or reason about.
             */
            @Size(max = 64) String conversationId) {
    }

    /**
     * What was understood, what was not, and what came back.
     *
     * <p>{@code understood} and {@code ignored} are part of the contract rather
     * than debugging output. An assistant that quietly drops half a sentence and
     * returns confident results is worse than one that says what it did: the
     * user cannot otherwise tell a filter that was applied from a filter that
     * was lost.
     */
    public record AssistantResponse(
            String conversationId,

            /** Which parser answered — "heuristic" today. */
            String interpretedBy,

            List<String> understood,
            List<String> ignored,

            /** The filters this turned into. Clients can hand it straight to /search. */
            SearchRequest criteria,

            /** A shareable URL for the same search. */
            String searchUrl,

            SearchResponse results,

            /** Plain-language summary of the above. */
            String reply,

            /** Set when the message was too vague to search well. */
            String followUpQuestion) {
    }
}
