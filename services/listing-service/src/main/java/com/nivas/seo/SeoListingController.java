package com.nivas.seo;

import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * The listing page's data for the web's server renderer (§3.2, BE1-04).
 *
 * <p>Live: 200 with a version ETag, so a CDN or the renderer revalidates for the
 * price of a 304. Gone: 410 with what the "no longer available" page needs.
 * Anything else: 404. Cache-Control is set here, per answer.
 */
@RestController
@RequestMapping("/api/v1/seo/listings")
@Tag(name = "SEO", description = "Listing pages for server rendering and search engines")
public class SeoListingController {

    static final String LIVE_CACHE = "public, max-age=60, s-maxage=300, stale-while-revalidate=600";
    static final String GONE_CACHE = "public, max-age=300";
    static final String RESOLVE_CACHE = "public, max-age=60";

    private final SeoListingService listings;

    public SeoListingController(SeoListingService listings) {
        this.listings = listings;
    }

    @GetMapping("/{ref}")
    @Operation(summary = "A listing page by ref: 200 live, 410 gone, 404 otherwise")
    public ResponseEntity<?> listing(@PathVariable String ref) {
        SeoListingService.Page page = listings.page(ref);
        if (page instanceof SeoListingService.GonePage gone) {
            return ResponseEntity.status(HttpStatus.GONE)
                    .header(HttpHeaders.CACHE_CONTROL, GONE_CACHE)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(gone.body());
        }
        SeoListingService.LivePage live = (SeoListingService.LivePage) page;
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, LIVE_CACHE)
                .eTag("W/\"" + ref + "-v" + live.version() + "\"");
        if (live.updatedAt() != null) {
            ok.lastModified(live.updatedAt());
        }
        return ok.body(live.body());
    }

    @GetMapping("/resolve")
    @Operation(summary = "Where a ref or id lives now: LIVE or GONE, with its current slug")
    public ResponseEntity<SeoListingResponse.Resolved> resolve(@RequestParam(required = false) String ref,
            @RequestParam(required = false) UUID id) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, RESOLVE_CACHE)
                .body(listings.resolve(ref, id));
    }
}
