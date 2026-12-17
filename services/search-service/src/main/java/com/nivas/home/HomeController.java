package com.nivas.home;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.home.dto.HomeDtos.HomePage;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping("/api/v1/home")
@Tag(name = "Home", description = "The national and per-city landing pages")
public class HomeController {

    private final HomeService homeService;
    private final HomeRepresentations representations;

    public HomeController(HomeService homeService, HomeRepresentations representations) {
        this.homeService = homeService;
        this.representations = representations;
    }

    /** Public and shared by everyone, so a CDN may hold it (backlog §3.4). */
    public static final String HOME_CACHE = "public, max-age=60, s-maxage=300";

    /** When the city could not be checked against the places directory. */
    static final String UNCHECKED_CACHE = "public, max-age=10";

    @GetMapping
    @Operation(summary = "The all-India home page; strong ETag and Last-Modified, 304 on If-None-Match")
    public ResponseEntity<HomePage> national() {
        return cacheable(homeService.national());
    }

    /**
     * A city's home page.
     *
     * <p>The city is a path variable rather than a query parameter because these
     * are real, indexable pages — {@code /mumbai} is a URL somebody links to,
     * and search engines treat a path far more kindly than a query string.
     */
    @GetMapping("/{city}")
    @Operation(summary = "A city home page, which may be under an exclusive takeover; 404 city_not_found "
            + "unless the slug, name or alias is an active city; strong ETag and Last-Modified, 304 on "
            + "If-None-Match")
    public ResponseEntity<HomePage> city(@PathVariable @Size(min = 2, max = 80) String city) {
        return cacheable(homeService.forCity(city));
    }

    /**
     * W3-QA1-BE2-3, §3.0.1: the page with its validators. Spring MVC answers a
     * GET whose If-None-Match matches the ETag (or, without one, whose
     * If-Modified-Since is not older than Last-Modified) with 304 and no body,
     * keeping these headers.
     */
    private ResponseEntity<HomePage> cacheable(HomePage fresh) {
        HomeRepresentations.Served served = representations.serve(fresh);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, fresh.unchecked() ? UNCHECKED_CACHE : HOME_CACHE)
                .eTag(served.etag())
                .lastModified(served.lastModified())
                .body(served.page());
    }
}
