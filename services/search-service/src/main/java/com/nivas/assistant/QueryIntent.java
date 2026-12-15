package com.nivas.assistant;

import java.util.ArrayList;
import java.util.List;

import com.nivas.search.dto.SearchDtos.SearchRequest;

/**
 * What a sentence was understood to mean.
 *
 * <p>Deliberately carries three things rather than one: the structured filters,
 * a plain-language account of what was understood, and the part of the sentence
 * that was <em>not</em> understood. The third is the important one — an
 * assistant that silently drops "close to a good school" and returns confident
 * results is worse than one that says it ignored the phrase, because the user
 * has no way to tell the difference between a filter applied and a filter lost.
 */
public record QueryIntent(
        SearchRequest request,

        /** One line per constraint that was recognised, in the order it was found. */
        List<String> understood,

        /**
         * Words that were recognised as meaningful but could not become a filter.
         *
         * <p>These are still passed to Elasticsearch as free text, so they
         * influence relevance even when they cannot narrow the result set.
         */
        List<String> unmatched,

        /** A question worth asking when the sentence was too vague to search well. */
        String followUp) {

    public static Builder from(String freeText) {
        return new Builder(freeText);
    }

    public boolean isVague() {
        return understood.isEmpty();
    }

    public static final class Builder {

        private final List<String> understood = new ArrayList<>();
        private final List<String> unmatched = new ArrayList<>();
        private final String freeText;

        private Builder(String freeText) {
            this.freeText = freeText;
        }

        public Builder understood(String description) {
            understood.add(description);
            return this;
        }

        public Builder unmatched(String phrase) {
            unmatched.add(phrase);
            return this;
        }

        public String freeText() {
            return freeText;
        }

        public QueryIntent build(SearchRequest request, String followUp) {
            return new QueryIntent(request, List.copyOf(understood), List.copyOf(unmatched), followUp);
        }
    }
}
