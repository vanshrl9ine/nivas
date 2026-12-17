package com.nivas.web;

import java.util.List;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

import com.nivas.common.GlobalExceptionHandler;
import com.nivas.common.exception.ApiException.FieldError;
import com.nivas.home.HomeController;
import com.nivas.search.DiscoveryController;
import com.nivas.search.SearchController;

import jakarta.validation.ConstraintViolationException;

/**
 * Query-parameter problems on the public read endpoints answer
 * {@code 400 invalid_parameter} (backlog §3.4, §3.10), whatever layer caught
 * them: bean validation on the bound search criteria, a value that would not
 * convert ({@code listingType=FOO}) or a constraint on a single parameter. The
 * shared handler calls those {@code validation_failed}, which is right for
 * request bodies; a search URL is not a form, and the web branches on one code.
 *
 * <p>Scoped to the read controllers and ordered ahead of the shared handler, so
 * nothing else in the service changes. The body is built by the shared handler,
 * so the problem shape stays identical.
 */
@RestControllerAdvice(assignableTypes = { SearchController.class, DiscoveryController.class,
        HomeController.class, com.nivas.seo.SitemapBucketsController.class,
        com.nivas.promoted.PromotedController.class, com.nivas.stats.PlaceStatsController.class,
        com.nivas.stats.InternalPriceStatsController.class, com.nivas.relax.RelaxationController.class,
        com.nivas.map.MapController.class })
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SearchParameterAdvice {

    private final GlobalExceptionHandler shared;

    public SearchParameterAdvice(GlobalExceptionHandler shared) {
        this.shared = shared;
    }

    @ExceptionHandler(BindException.class)
    public ResponseEntity<ProblemDetail> handleBinding(BindException ex) {
        List<FieldError> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> new FieldError(error.getField(), SearchApiException.INVALID_PARAMETER,
                        error.isBindingFailure() || error.getDefaultMessage() == null
                                ? "is invalid" : error.getDefaultMessage()))
                .toList();
        String detail = errors.isEmpty() ? "A query parameter is not valid"
                : "'" + errors.get(0).field() + "' " + errors.get(0).message();
        return shared.handleApiException(new SearchApiException(HttpStatus.BAD_REQUEST,
                SearchApiException.INVALID_PARAMETER, detail, errors));
    }

    @ExceptionHandler({ HandlerMethodValidationException.class, ConstraintViolationException.class,
            org.springframework.web.bind.MissingServletRequestParameterException.class })
    public ResponseEntity<ProblemDetail> handleParameter(Exception ex) {
        return shared.handleApiException(SearchApiException.invalidParameter("A query parameter is not valid"));
    }
}
