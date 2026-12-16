package com.nivas.media;

import java.time.Duration;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.RateLimitExceededException;

/** The media API's errors (§3.13). */
public final class MediaProblems {

    private MediaProblems() {
    }

    public static final class UploadsDisabled extends ApiException {
        public UploadsDisabled() {
            super(HttpStatus.SERVICE_UNAVAILABLE, "uploads_disabled",
                    "Photo uploads are switched off. Add photos by pasting image links instead.");
        }
    }

    public static final class UnsupportedType extends ApiException {
        public UnsupportedType(String message) {
            super(HttpStatus.BAD_REQUEST, "unsupported_type", message);
        }
    }

    public static final class FileTooLarge extends ApiException {
        public FileTooLarge() {
            super(HttpStatus.BAD_REQUEST, "file_too_large", "Photos can be at most 10 MB");
        }
    }

    public static final class UploadMissing extends ApiException {
        public UploadMissing() {
            super(HttpStatus.CONFLICT, "upload_missing",
                    "The photo did not arrive in full. Upload it again.");
        }
    }

    public static final class UploadNotFound extends ApiException {
        public UploadNotFound() {
            super(HttpStatus.NOT_FOUND, "upload_not_found", "No such upload");
        }
    }

    /** 429 {@code upload_quota}: too many uploads this hour, or too many not yet on a listing. */
    public static final class UploadQuota extends RateLimitExceededException {
        public UploadQuota(String message, Duration retryAfter) {
            super(message, retryAfter);
        }

        @Override
        public String getCode() {
            return "upload_quota";
        }
    }
}
