package com.nivas.contact;

import java.time.Instant;

import jakarta.validation.constraints.Size;

public final class ContactRevealDtos {

    private ContactRevealDtos() {
    }

    /** The body is optional; {@code promotionToken} is forwarded uninterpreted in the lead event (F-08). */
    public record ContactRevealRequest(@Size(max = 512) String promotionToken) {
    }

    /** §3.5. {@code toString} leaves the number out, so the answer cannot leak through a log line. */
    public record ContactRevealResponse(String phone, String displayPhone, String whatsappUrl, Seller seller,
            Address address, Instant revealedAt) {

        @Override
        public String toString() {
            return "ContactRevealResponse[revealedAt=" + revealedAt + "]";
        }
    }

    public record Seller(String displayName, String type) {
    }

    /** Only for PRIVATE addresses (F-27, BE3-15); null until then. */
    public record Address(String line, String pincode) {
    }
}
