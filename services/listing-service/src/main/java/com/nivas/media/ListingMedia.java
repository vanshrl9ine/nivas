package com.nivas.media;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.nivas.catalog.domain.Property;
import com.nivas.catalog.domain.PropertyImage;

/**
 * What happens to a listing's uploaded photos when moderation removes or
 * restores it (review B1-W2-6). A takedown takes them off the listing, so the
 * normal cleanup deletes them after its grace period; a takedown for a legal
 * request or prohibited content deletes their public files at once, after the
 * takedown commits. A restore puts back only the photos that still exist.
 *
 * <p>CDN copies expire on their own cache lifetime; purging them is an
 * operations step (launch runbook), not something this service can do.
 */
@Component
public class ListingMedia {

    private static final Logger log = LoggerFactory.getLogger(ListingMedia.class);

    private final MediaUploads uploads;
    private final ObjectProvider<MediaStorage> storage;
    private final Clock clock;

    public ListingMedia(MediaUploads uploads, ObjectProvider<MediaStorage> storage, Clock clock) {
        this.uploads = uploads;
        this.storage = storage;
        this.clock = clock;
    }

    /**
     * @param purge delete the public files now rather than after the grace period
     * @return how many uploads were taken off the listing
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int release(UUID propertyId, boolean purge) {
        Instant now = clock.instant();
        List<UUID> detached = uploads.detachAll(propertyId, now);
        if (purge) {
            List<UUID> marked = detached.stream().filter(id -> uploads.markDeleted(id, now)).toList();
            if (!marked.isEmpty()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        deleteFiles(marked);
                    }
                });
            }
        }
        return detached.size();
    }

    /**
     * Before a restore: drops the listing's uploaded photos whose files are
     * gone, so the restored page has no broken images.
     *
     * @return how many photos were dropped
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int dropDeleted(Property property) {
        List<UUID> ids = property.getImages().stream().map(PropertyImage::getMediaId).filter(Objects::nonNull)
                .toList();
        Set<UUID> gone = uploads.deleted(ids);
        if (gone.isEmpty()) {
            return 0;
        }
        List<PropertyImage> kept = property.getImages().stream()
                .sorted(java.util.Comparator.comparingInt(PropertyImage::getPosition))
                .filter(image -> image.getMediaId() == null || !gone.contains(image.getMediaId()))
                .map(image -> new PropertyImage(image.getUrl(), image.getCaption(), (short) 0, image.getWidth(),
                        image.getHeight(), image.getMediaId()))
                .toList();
        property.replaceImages(kept);
        return gone.size();
    }

    private void deleteFiles(List<UUID> ids) {
        MediaStorage files = storage.getIfAvailable();
        if (files == null) {
            return;
        }
        for (UUID id : ids) {
            try {
                for (int width : ImageProcessor.WIDTHS) {
                    files.deletePublic(MediaUpload.publicKey(id, width + ".jpg"));
                }
                files.deletePublic(MediaUpload.publicKey(id, "og.jpg"));
            } catch (RuntimeException e) {
                log.warn("Could not delete the public files of upload {}: {}", id, e.getClass().getSimpleName());
            }
        }
        log.info("Deleted the public files of {} photo(s) of a removed listing", ids.size());
    }
}
