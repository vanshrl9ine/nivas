package com.nivas.seo;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * The listing sitemap feed the web turns into sitemap files (§3.3, BE1-06).
 * Items carry listing and seller type so the web can split its files by them.
 */
@RestController
@RequestMapping("/api/v1/seo/sitemap/listings")
@Tag(name = "SEO", description = "Listing pages for server rendering and search engines")
public class SitemapFeedController {

    static final String CACHE = "public, max-age=900";

    private final SitemapFeedService feed;

    public SitemapFeedController(SitemapFeedService feed) {
        this.feed = feed;
    }

    @GetMapping
    @Operation(summary = "Shards with live listings, their counts and last change")
    public ResponseEntity<SitemapFeedService.Index> index() {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, CACHE).body(feed.index());
    }

    @GetMapping("/{shard}")
    @Operation(summary = "One shard's live listings in listing order; 404 shard_not_found when empty")
    public ResponseEntity<SitemapFeedService.ShardPage> shard(@PathVariable long shard) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, CACHE).body(feed.shard(shard));
    }
}
