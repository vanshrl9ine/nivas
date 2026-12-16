package com.nivas.assistant;

import com.nivas.search.dto.SearchDtos.SearchRequest;

/**
 * Turns a sentence into search filters.
 *
 * <p>A port, for the same reason the payment gateway is one: the default
 * implementation is deterministic and runs anywhere with no account and no key,
 * and a model-backed implementation can be swapped in behind the same contract
 * without anything above it changing.
 *
 * <p>Be precise about what the default actually is. {@link HeuristicParser} is
 * rule-based extraction over a domain vocabulary, combined with Elasticsearch's
 * own relevance scoring for whatever it cannot turn into a filter. That is a
 * hybrid retrieval system, not a learned model, and calling it one would be a
 * lie a single question would expose. What it buys is that the extraction is
 * inspectable, costs nothing per query, and cannot hallucinate a filter the user
 * never asked for.
 */
public interface NaturalLanguageParser {

    /** A short name for logs and for telling the client which parser answered. */
    String name();

    /**
     * @param message  what the user typed
     * @param previous the request being refined, or null to start fresh. Refining
     *                 rather than replacing is what makes "actually, make it three
     *                 bedrooms" work.
     */
    QueryIntent parse(String message, SearchRequest previous);
}
