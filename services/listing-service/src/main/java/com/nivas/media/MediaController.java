package com.nivas.media;

import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/** Photo uploads straight to storage (§3.13, BE1-14). */
@RestController
@RequestMapping("/api/v1/media")
@Tag(name = "Media", description = "Photo uploads")
public class MediaController {

    public record UploadRequest(@NotBlank String contentType, @NotNull Long sizeBytes) {
    }

    private final MediaService media;

    public MediaController(MediaService media) {
        this.media = media;
    }

    @GetMapping("/config")
    @Operation(summary = "Whether uploads are on, and their limits; the form shows link inputs when they are off")
    public ResponseEntity<MediaService.Config> config() {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "public, max-age=300").body(media.config());
    }

    @PostMapping("/uploads")
    @Operation(summary = "A presigned PUT for one photo, valid for 5 minutes")
    public ResponseEntity<MediaService.UploadTicket> request(@Valid @RequestBody UploadRequest body,
            @CurrentUser AppUserPrincipal principal) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(media.request(principal.getId(), body.contentType(), body.sizeBytes()));
    }

    @PostMapping("/uploads/{id}/complete")
    @Operation(summary = "The photo is in storage: queue it for processing")
    public ResponseEntity<Map<String, String>> complete(@PathVariable UUID id,
            @CurrentUser AppUserPrincipal principal) {
        return ResponseEntity.accepted().body(Map.of("status", media.complete(principal.getId(), id)));
    }

    @GetMapping("/uploads/{id}")
    @Operation(summary = "Processing status, and the image URLs once ready")
    public ResponseEntity<MediaService.Status> status(@PathVariable UUID id,
            @CurrentUser AppUserPrincipal principal) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(media.status(principal.getId(), id));
    }
}
