package com.nivas.assistant;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriComponentsBuilder;

import com.nivas.assistant.dto.AssistantDtos.AssistantResponse;
import com.nivas.search.PropertySearchService;
import com.nivas.search.dto.SearchDtos.SearchRequest;
import com.nivas.search.dto.SearchDtos.SearchResponse;

import tools.jackson.databind.ObjectMapper;

/**
 * Conversational search.
 *
 * <p>Two jobs. Turn a sentence into filters — delegated to a
 * {@link NaturalLanguageParser} — and remember what was already said, so
 * "actually make it three bedrooms" narrows the previous search rather than
 * starting a new one.
 *
 * <p>Conversation state lives in Redis with a short TTL, keyed by an opaque id
 * handed back to the client. Not in a session, because the API is stateless and
 * horizontally scaled; not in Postgres, because an abandoned conversation is
 * worthless in an hour and nobody should be running a cleanup job for it.
 */
@Service
public class PropertyAssistantService {

    private static final Logger log = LoggerFactory.getLogger(PropertyAssistantService.class);

    private static final String KEY_PREFIX = "nivas:assistant:";
    private static final Duration CONVERSATION_TTL = Duration.ofHours(1);
    private static final int RESULT_SIZE = 12;

    private final NaturalLanguageParser parser;
    private final PropertySearchService searchService;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public PropertyAssistantService(NaturalLanguageParser parser, PropertySearchService searchService,
            StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.parser = parser;
        this.searchService = searchService;
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    public AssistantResponse answer(String message, String conversationId) {
        String conversation = conversationId == null || conversationId.isBlank()
                ? UUID.randomUUID().toString()
                : conversationId;

        SearchRequest previous = load(conversation);
        QueryIntent intent = parser.parse(message, previous);

        SearchRequest criteria = intent.request().refine(
                null, intent.request().sort(), 0, RESULT_SIZE);

        SearchResponse results = searchService.search(criteria);
        save(conversation, criteria);

        /*
         * Describes the merged criteria, not the filters this one message added.
         * In a conversation those differ, and reporting the delta misleads: after
         * "actually make it under 3 crore" the assistant would have said
         * "nothing matches budget up to ₹3cr" while the search it actually ran
         * still carried the bedrooms, the locality and the facing — sending the
         * user to widen the wrong thing.
         */
        List<String> active = CriteriaDescriber.describe(criteria);

        return new AssistantResponse(
                conversation,
                parser.name(),
                active,
                intent.unmatched(),
                criteria,
                shareableUrl(criteria),
                results,
                reply(active, intent, results),
                // Only worth asking when there is genuinely nothing to go on.
                // Mid-conversation the assistant already knows the city and the
                // budget, and asking again reads as though it forgot.
                active.isEmpty() ? intent.followUp() : null);
    }

    /** Ends a conversation, so the next message starts from nothing. */
    public void reset(String conversationId) {
        if (conversationId != null && !conversationId.isBlank()) {
            redis.delete(KEY_PREFIX + conversationId);
        }
    }

    // -- state ---------------------------------------------------------------

    private SearchRequest load(String conversationId) {
        try {
            String stored = redis.opsForValue().get(KEY_PREFIX + conversationId);
            return stored == null ? null : objectMapper.readValue(stored, SearchRequest.class);
        } catch (RuntimeException ex) {
            // A conversation that cannot be read is not worth failing a search
            // for: the user simply starts from a clean slate.
            log.debug("Could not read conversation {}", conversationId, ex);
            return null;
        }
    }

    private void save(String conversationId, SearchRequest criteria) {
        try {
            redis.opsForValue().set(KEY_PREFIX + conversationId,
                    objectMapper.writeValueAsString(criteria), CONVERSATION_TTL);
        } catch (RuntimeException ex) {
            log.debug("Could not store conversation {}", conversationId, ex);
        }
    }

    // -- presentation --------------------------------------------------------

    /**
     * A link to the same search on the normal results page.
     *
     * <p>The assistant is a way in, not a walled garden: whatever it worked out
     * should be shareable, bookmarkable and editable with the ordinary filters.
     */
    private String shareableUrl(SearchRequest criteria) {
        UriComponentsBuilder url = UriComponentsBuilder.fromPath("/search");
        if (criteria.q() != null && !criteria.q().isBlank()) {
            url.queryParam("q", criteria.q());
        }
        if (criteria.city() != null) {
            url.queryParam("city", criteria.city().toLowerCase());
        }
        if (criteria.listingType() != null) {
            url.queryParam("listingType", criteria.listingType());
        }
        if (criteria.minPrice() != null) {
            url.queryParam("minPrice", criteria.minPrice().toPlainString());
        }
        if (criteria.maxPrice() != null) {
            url.queryParam("maxPrice", criteria.maxPrice().toPlainString());
        }
        if (criteria.bedrooms() != null) {
            criteria.bedrooms().forEach(b -> url.queryParam("bedrooms", b));
        }
        if (criteria.localitySlugs() != null) {
            criteria.localitySlugs().forEach(slug -> url.queryParam("localitySlugs", slug));
        }
        if (criteria.amenities() != null) {
            criteria.amenities().forEach(a -> url.queryParam("amenities", a));
        }
        return url.build().toUriString();
    }

    private static String reply(List<String> active, QueryIntent intent, SearchResponse results) {
        long total = results.results().totalElements();

        if (active.isEmpty()) {
            return "I could not pin down any filters from that, so here are the newest listings.";
        }

        String constraints = String.join(", ", active);
        String head = total == 0
                ? "Nothing matches " + constraints + " right now."
                : "%d %s matching %s.".formatted(total, total == 1 ? "home" : "homes", constraints);

        if (!intent.unmatched().isEmpty()) {
            // Said out loud on purpose. The words were used to rank rather than
            // to filter, and a user who is not told that will assume otherwise.
            head += " I used \"" + String.join(" ", intent.unmatched())
                    + "\" to rank the results rather than to filter them.";
        }
        if (total == 0) {
            head += " Try widening the budget or removing a must-have.";
        }
        return head;
    }

    /** Exposed so the controller can report which parser is active. */
    public String parserName() {
        return parser.name();
    }

    /** Unused today; kept so a caller can enumerate a conversation's filters. */
    public List<String> describe(QueryIntent intent) {
        return intent.understood();
    }
}
