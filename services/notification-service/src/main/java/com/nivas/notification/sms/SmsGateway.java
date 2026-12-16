package com.nivas.notification.sms;

import java.util.UUID;

/**
 * The SMS vendor, behind one call (tech-design §A5.2). Vendor field names live
 * only in the implementation.
 *
 * <p>Throws {@link SmsGatewayException} when the vendor did not take the
 * message; {@code retryable} says whether trying again could help.
 */
public interface SmsGateway {

    SmsResult send(SmsRequest request);

    /** A short name for metrics and readiness ("logging", "exotel"). */
    String name();

    enum Kind {
        OTP,
        TRANSACTIONAL
    }

    /**
     * @param toE164            {@code +91} and ten digits
     * @param text              exactly the DLT-registered text with its variables filled
     * @param maskedText        the same text with secrets (codes) masked: the only form a log may show
     * @param statusCallbackUrl where the vendor reports delivery; null for none
     */
    record SmsRequest(UUID deliveryId, String toE164, String senderId, String dltEntityId, String dltTemplateId,
            String text, String maskedText, Kind kind, String statusCallbackUrl) {

        /** Never prints the number or the text (which may hold a code). */
        @Override
        public String toString() {
            return "SmsRequest[delivery=" + deliveryId + ", template=" + dltTemplateId + ", kind=" + kind + "]";
        }
    }

    /** @param providerMessageId the vendor's id for the message, when it gives one */
    record SmsResult(String providerMessageId, String providerStatus) {
    }

    class SmsGatewayException extends RuntimeException {

        private final boolean retryable;

        public SmsGatewayException(String message, boolean retryable, Throwable cause) {
            super(message, cause);
            this.retryable = retryable;
        }

        public boolean retryable() {
            return retryable;
        }
    }
}
