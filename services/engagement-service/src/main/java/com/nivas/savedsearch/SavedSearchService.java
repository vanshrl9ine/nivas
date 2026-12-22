package com.nivas.savedsearch;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.common.exception.BadRequestException;
import com.nivas.common.exception.ConflictException;
import com.nivas.common.exception.NotFoundException;
import com.nivas.savedsearch.domain.SavedSearch;
import com.nivas.savedsearch.dto.SavedSearchDtos.SavedSearchResponse;
import com.nivas.savedsearch.dto.SavedSearchDtos.UpsertSavedSearchRequest;
import com.nivas.searchclient.SearchClient;
import com.nivas.searchclient.SearchDtos.SearchRequest;
import com.nivas.searchclient.SearchDtos.SearchResponse;
import com.nivas.users.DeletedUsers;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class SavedSearchService {

    private static final Logger log = LoggerFactory.getLogger(SavedSearchService.class);

    /**
     * A cap, not a business rule. Saved searches are evaluated on a schedule, so
     * an unbounded number per user is a self-inflicted denial of service.
     */
    private static final int MAX_PER_USER = 25;

    private final SavedSearchRepository repository;
    private final SearchClient searchClient;
    private final ObjectMapper objectMapper;
    private final DeletedUsers deletedUsers;
    private final TransactionTemplate tx;

    public SavedSearchService(SavedSearchRepository repository, SearchClient searchClient,
            ObjectMapper objectMapper, DeletedUsers deletedUsers, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.searchClient = searchClient;
        this.objectMapper = objectMapper;
        this.deletedUsers = deletedUsers;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /*
     * The write methods commit first and only then build the response, because
     * the response carries a new-match count that costs a call to search-service.
     * Holding a database connection across an HTTP call would let a slow
     * search-service drain the pool for every endpoint in this service.
     */

    public SavedSearchResponse create(UUID userId, UpsertSavedSearchRequest request) {
        return toResponse(tx.execute(status -> insert(userId, request)), true);
    }

    public SavedSearchResponse update(UUID id, UUID userId, UpsertSavedSearchRequest request) {
        return toResponse(tx.execute(status -> {
            SavedSearch saved = requireOwned(id, userId);
            saved.update(request.name().trim(), serialise(request.criteria()), request.alertFrequency());
            if (request.channels() != null) {
                saved.setChannels(request.channels().email(), request.channels().inApp());
            }
            return repository.save(saved);
        }), true);
    }

    private SavedSearch insert(UUID userId, UpsertSavedSearchRequest request) {
        deletedUsers.refuse(userId);
        if (repository.countByUserId(userId) >= MAX_PER_USER) {
            throw new BadRequestException(
                    "You can keep at most " + MAX_PER_USER + " saved searches. Delete one to add another.");
        }
        if (repository.existsByUserIdAndName(userId, request.name().trim())) {
            throw new ConflictException("You already have a saved search called \"" + request.name().trim() + "\"");
        }

        SavedSearch created = new SavedSearch(
                userId, request.name().trim(), serialise(request.criteria()), request.alertFrequency());
        if (request.channels() != null) {
            created.setChannels(request.channels().email(), request.channels().inApp());
        }
        SavedSearch saved = repository.save(created);

        log.info("Saved search {} created for user {}", saved.getId(), userId);
        return saved;
    }

    public List<SavedSearchResponse> list(UUID userId) {
        return repository.findByUserIdOrderByCreatedAtDesc(userId).stream()
                // Each response costs one search-service count, so this is N calls
                // for N saved searches. Bounded by MAX_PER_USER and only paid on a
                // page the user opens deliberately; a failing search-service turns
                // the badges to zero rather than failing the page.
                .map(saved -> toResponse(saved, true))
                .toList();
    }

    /**
     * Runs a saved search now and returns the results, as if the user re-ran it.
     *
     * <p>Not transactional, for the reason above.
     */
    public SearchResponse run(UUID id, UUID userId) {
        SearchRequest criteria = deserialise(requireOwned(id, userId).getCriteria());
        return searchClient.search(criteria);
    }

    @Transactional
    public void delete(UUID id, UUID userId) {
        repository.delete(requireOwned(id, userId));
    }

    private SavedSearch requireOwned(UUID id, UUID userId) {
        // Scoping the lookup by user is deliberate: a plain findById plus an
        // ownership check leaks existence through the difference between 403 and 404.
        return repository.findByIdAndUserId(id, userId)
                .orElseThrow(() -> NotFoundException.of("Saved search", id));
    }

    SavedSearchResponse toResponse(SavedSearch saved, boolean includeNewMatches) {
        SearchRequest criteria = deserialise(saved.getCriteria());
        long newMatches = includeNewMatches ? countNewMatches(saved, criteria) : 0;

        return new SavedSearchResponse(
                saved.getId(),
                saved.getName(),
                criteria,
                saved.getAlertFrequency(),
                new com.nivas.savedsearch.dto.SavedSearchDtos.Channels(saved.isEmailAlerts(), saved.isInAppAlerts()),
                saved.getLastAlertedAt(),
                saved.getCreatedAt(),
                newMatches);
    }

    /** How many matches have appeared since the user was last told about this search. */
    long countNewMatches(SavedSearch saved, SearchRequest criteria) {
        // A badge on a list page is never worth failing the page for.
        return searchClient.trySearch(withWatermark(criteria, saved))
                .map(response -> response.results().totalElements())
                .orElse(0L);
    }

    /**
     * Rewrites the stored criteria to ask only for what is new.
     *
     * <p>Page size is forced to zero because only the total is wanted — fetching
     * documents to then discard them is pure waste when there are hundreds of
     * saved searches to evaluate.
     */
    static SearchRequest withWatermark(SearchRequest criteria, SavedSearch saved) {
        return criteria.refine(saved.alertWatermark(), criteria.sort(), 0, 1);
    }

    private String serialise(SearchRequest criteria) {
        try {
            return objectMapper.writeValueAsString(criteria);
        } catch (JacksonException ex) {
            throw new BadRequestException("Those search criteria could not be saved");
        }
    }

    SearchRequest deserialise(String criteria) {
        try {
            return objectMapper.readValue(criteria, SearchRequest.class);
        } catch (JacksonException ex) {
            // Stored by an older version of the app whose shape no longer parses.
            throw new IllegalStateException("Stored search criteria are no longer readable", ex);
        }
    }
}
