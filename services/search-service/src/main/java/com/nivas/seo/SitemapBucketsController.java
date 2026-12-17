package com.nivas.seo;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/api/v1/seo/sitemap/buckets")
@Tag(name = "SEO", description = "Feeds the website builds its sitemaps from")
public class SitemapBucketsController {

    /** The web regenerates sitemaps on a 900 s cycle (tech-design §1.5). */
    static final String CACHE = "public, max-age=900";

    private final SitemapBucketsService service;

    public SitemapBucketsController(SitemapBucketsService service) {
        this.service = service;
    }

    @GetMapping
    @Operation(summary = "ACTIVE listings grouped for sitemaps and landing counts, 1,000 buckets a page; "
            + "pass the previous page's 'after' to continue")
    public ResponseEntity<SitemapBucketsService.BucketPage> buckets(
            @RequestParam(required = false) String after) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, CACHE).body(service.page(after));
    }
}
