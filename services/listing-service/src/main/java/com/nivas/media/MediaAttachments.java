package com.nivas.media;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.catalog.domain.Property;
import com.nivas.catalog.domain.PropertyImage;
import com.nivas.catalog.dto.PropertyDtos.ImagePayload;
import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.ValidationException;
import com.nivas.contracts.identity.Role;
import com.nivas.security.AppUserPrincipal;

/**
 * Turns a listing's {@code images[]} into stored images (§A5.4 step 5).
 *
 * <p>An uploaded photo must be READY, belong to the listing's seller and not be
 * on another listing; it is stored as its 1600 px derivative. A pasted link
 * must be https from an allowed host, unless the listing already had it, so an
 * old listing still saves after the rule arrived (PM-1). A pasted link never
 * has a query or a fragment: that part is seller-chosen text that would be
 * published with the photo (wave-2 privacy gate), so a new link with one is
 * refused and a link the listing already had loses it. Runs inside the
 * listing write, holding row locks on the uploads it uses.
 */
@Component
public class MediaAttachments {

    private final MediaUploads uploads;
    private final MediaProperties properties;
    private final Clock clock;

    public MediaAttachments(MediaUploads uploads, MediaProperties properties, Clock clock) {
        this.uploads = uploads;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public List<PropertyImage> resolve(List<ImagePayload> images, Property property, AppUserPrincipal principal) {
        List<ApiException.FieldError> errors = new ArrayList<>();
        if (images.size() > MediaProperties.MAX_PER_LISTING) {
            throw new ValidationException("A listing can have at most 20 photos", List.of(
                    new ApiException.FieldError("images", "too_many_images", "can have at most 20 photos")));
        }
        Set<String> existing = property.getImages().stream().map(PropertyImage::getUrl).collect(Collectors.toSet());
        List<UUID> wanted = new ArrayList<>();
        for (ImagePayload image : images) {
            UUID id = mediaId(image);
            if (id != null) {
                wanted.add(id);
            }
        }
        Map<UUID, MediaUpload> rows = uploads.lockAll(new LinkedHashSet<>(wanted)).stream()
                .collect(Collectors.toMap(MediaUpload::id, Function.identity()));

        List<PropertyImage> result = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        for (int i = 0; i < images.size(); i++) {
            ImagePayload image = images.get(i);
            UUID id = mediaId(image);
            if (id != null) {
                MediaUpload upload = rows.get(id);
                String field = "images[" + i + "].mediaId";
                if (upload == null || !mayUse(upload, property, principal) || !seen.add(id)) {
                    errors.add(new ApiException.FieldError(field, "media_not_owned",
                            "is not a photo you uploaded for this listing"));
                } else if (!MediaUpload.READY.equals(upload.status())) {
                    errors.add(new ApiException.FieldError(field, "media_not_ready",
                            "is still being processed, or could not be used"));
                } else {
                    result.add(new PropertyImage(properties.publicUrl(MediaUpload.publicKey(id, "1600.jpg")),
                            image.caption(), (short) 0, upload.width(), upload.height(), id));
                }
            } else if (image.url() == null || image.url().isBlank()) {
                errors.add(new ApiException.FieldError("images[" + i + "].url", null,
                        "give a link or an uploaded photo"));
            } else {
                String url = image.url().trim();
                boolean legacy = existing.contains(url);
                if (legacy) {
                    // Saved before links lost their query: keep the photo, not the seller's text.
                    url = withoutQueryOrFragment(url);
                } else if (hasQueryOrFragment(url)) {
                    errors.add(new ApiException.FieldError("images[" + i + "].url", "image_url_has_query",
                            "must be a link without a '?' or '#' part"));
                    continue;
                }
                if (!legacy && !properties.isAllowedImageUrl(url)) {
                    errors.add(new ApiException.FieldError("images[" + i + "].url", "image_host_not_allowed",
                            "must be an https link from an allowed image host, or an uploaded photo"));
                } else {
                    result.add(new PropertyImage(url, image.caption(), (short) 0, image.width(), image.height()));
                }
            }
        }
        if (!errors.isEmpty()) {
            throw new ValidationException("Some photos cannot be used", errors);
        }
        return result;
    }

    /** Whether a link carries a '?' query or a '#' fragment, even an empty one. */
    public static boolean hasQueryOrFragment(String url) {
        return url.indexOf('?') >= 0 || url.indexOf('#') >= 0;
    }

    /** The link up to its first '?' or '#'. */
    public static String withoutQueryOrFragment(String url) {
        int query = url.indexOf('?');
        int fragment = url.indexOf('#');
        int end = query < 0 ? fragment : fragment < 0 ? query : Math.min(query, fragment);
        return end < 0 ? url : url.substring(0, end);
    }

    /** Records which uploads the saved listing shows; the rest of its old ones start their 7-day clock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void attached(Property property) {
        List<UUID> ids = property.getImages().stream().map(PropertyImage::getMediaId)
                .filter(java.util.Objects::nonNull).toList();
        uploads.attach(property.getId(), ids, clock.instant());
    }

    /**
     * The upload behind an image: its {@code mediaId}, or one of our own
     * derivative links sent back as a {@code url} (a client re-saving what it
     * read), so the link to the upload is not lost.
     */
    private UUID mediaId(ImagePayload image) {
        if (image.mediaId() != null) {
            return image.mediaId();
        }
        if (image.url() == null) {
            return null;
        }
        String prefix = properties.publicUrl("m/");
        String url = image.url().trim();
        if (!url.startsWith(prefix)) {
            return null;
        }
        String rest = url.substring(prefix.length());
        int slash = rest.indexOf('/');
        try {
            return slash == 36 ? UUID.fromString(rest.substring(0, slash)) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean mayUse(MediaUpload upload, Property property, AppUserPrincipal principal) {
        boolean ownersPhoto = upload.ownerId().equals(property.getOwnerId())
                || (principal.getRole() == Role.ADMIN && upload.ownerId().equals(principal.getId()));
        boolean free = upload.attachedPropertyId() == null
                || (property.getId() != null && upload.attachedPropertyId().equals(property.getId()));
        return ownersPhoto && free;
    }
}
