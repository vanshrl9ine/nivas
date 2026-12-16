package com.nivas.common;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import org.hibernate.query.sqm.UnknownPathException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.data.core.TypeInformation;
import org.springframework.data.core.PropertyReferenceException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * API-11: malformed path and query values, and sorts on properties that do
 * not exist, are the caller's mistake. They used to reach the catch-all and
 * come back as a 500 with an error log in every service.
 */
class GlobalExceptionHandlerTest {

    enum Colour { RED, GREEN }

    record Thing(String name) {
    }

    record Query(Integer page) {
    }

    @RestController
    static class Probe {

        @GetMapping("/things/{id}")
        String byId(@PathVariable UUID id) {
            return id.toString();
        }

        @GetMapping("/things")
        String list(@RequestParam(required = false) Colour colour, @RequestParam(defaultValue = "7") int days) {
            return colour + "/" + days;
        }

        @GetMapping("/query")
        String query(@jakarta.validation.Valid Query query) {
            return query.toString();
        }

        @GetMapping("/many")
        String many(@RequestParam List<UUID> ids) {
            return ids.toString();
        }

        @GetMapping("/sorted")
        String sorted() {
            throw new PropertyReferenceException("bogus", TypeInformation.of(Thing.class), List.of());
        }

        @GetMapping("/sorted-jpql")
        String sortedJpql() {
            throw new InvalidDataAccessApiUsageException("Could not resolve attribute 'bogus'",
                    new UnknownPathException("Could not resolve attribute 'bogus' of 'Lead'"));
        }

        @GetMapping("/incomplete")
        String incomplete() {
            throw new com.nivas.common.exception.ValidationException("Needs a photo and a price", List.of(
                    new com.nivas.common.exception.ApiException.FieldError("images", "needs at least one photo"),
                    new com.nivas.common.exception.ApiException.FieldError("price", "must be above zero")));
        }

        @GetMapping("/unknown-city")
        String unknownCity() {
            throw new com.nivas.common.exception.ValidationException("Unknown city", List.of(
                    new com.nivas.common.exception.ApiException.FieldError("city", "unknown_city",
                            "is not a city we list yet")));
        }

        @GetMapping("/overflow")
        String overflow() {
            throw new org.springframework.dao.DataIntegrityViolationException("could not execute statement",
                    new java.sql.SQLException("ERROR: numeric field overflow", "22003"));
        }

        @GetMapping("/duplicate")
        String duplicate() {
            throw new org.springframework.dao.DataIntegrityViolationException("could not execute statement",
                    new java.sql.SQLException("duplicate key value violates unique constraint", "23505"));
        }

        @GetMapping("/misuse")
        String misuse() {
            throw new InvalidDataAccessApiUsageException("a programming error, not the caller's");
        }
    }

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new Probe()).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    @DisplayName("a path value of the wrong type is a 400 naming the parameter")
    void pathTypeMismatch() throws Exception {
        mvc.perform(get("/things/abc")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_parameter"))
                .andExpect(jsonPath("$.detail").value("'id' is not a valid UUID"));
    }

    @Test
    @DisplayName("an unknown enum value or a non-number in a query is a 400")
    void queryTypeMismatch() throws Exception {
        mvc.perform(get("/things").param("colour", "FOO")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_parameter"))
                .andExpect(jsonPath("$.detail").value("'colour' must be one of RED, GREEN"));
        mvc.perform(get("/things").param("days", "abc")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("'days' is not a valid number"));
    }

    @Test
    @DisplayName("a list or query-object value of the wrong type is a 400 without converter internals")
    void collectionAndQueryObjectMismatch() throws Exception {
        mvc.perform(get("/many").param("ids", "abc")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("'ids' contains a value that is not valid"));
        mvc.perform(get("/query").param("page", "abc")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("validation_failed"))
                .andExpect(jsonPath("$.errors[0].field").value("page"))
                .andExpect(jsonPath("$.errors[0].message").value("is invalid"));
    }

    @Test
    @DisplayName("sorting on a property that does not exist is a 400, from Spring Data or from JPQL")
    void unknownSort() throws Exception {
        mvc.perform(get("/sorted")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_sort"))
                .andExpect(jsonPath("$.detail").value("Cannot sort by 'bogus'"));
        mvc.perform(get("/sorted-jpql").accept(MediaType.APPLICATION_JSON)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_sort"));
    }

    @Test
    @DisplayName("API-17: a value the database cannot hold is a 400; a real conflict stays a 409")
    void dataExceptionsAreBadRequests() throws Exception {
        mvc.perform(get("/overflow")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("invalid_value"));
        mvc.perform(get("/duplicate")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("constraint_violation"));
    }

    @Test
    @DisplayName("a validation exception carries every field problem, in the body-validation shape")
    void validationExceptionListsFields() throws Exception {
        mvc.perform(get("/incomplete")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("validation_failed"))
                .andExpect(jsonPath("$.detail").value("Needs a photo and a price"))
                .andExpect(jsonPath("$.errors[0].field").value("images"))
                .andExpect(jsonPath("$.errors[1].message").value("must be above zero"));
    }

    @Test
    @DisplayName("a field error with a code carries it; one without has no code member")
    void fieldErrorCodes() throws Exception {
        mvc.perform(get("/unknown-city")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("validation_failed"))
                .andExpect(jsonPath("$.errors[0].field").value("city"))
                .andExpect(jsonPath("$.errors[0].code").value("unknown_city"))
                .andExpect(jsonPath("$.errors[0].message").value("is not a city we list yet"));
        mvc.perform(get("/incomplete"))
                .andExpect(jsonPath("$.errors[0].code").doesNotExist());
    }

    @Test
    @DisplayName("other data-access misuse is still our bug, not the caller's")
    void otherMisuseIsStillA500() throws Exception {
        mvc.perform(get("/misuse")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("internal_error"));
    }
}
