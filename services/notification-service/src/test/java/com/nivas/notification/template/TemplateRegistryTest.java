package com.nivas.notification.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.nivas.notification.NotificationChannel;

class TemplateRegistryTest {

    private final TemplateRegistry registry = new TemplateRegistry();

    @Test
    void everyTemplateInUseIsKnown() {
        for (String id : new String[] { "otp.login", "otp.sign_in", "otp.verify_phone", "otp.lead_contact",
                "auth.password_reset_email", "auth.password_reset_sms", "lead.new", "lead.contact_revealed",
                "lead.follow-up", "saved-search.alert", "billing.receipt", "billing.refund_issued", "listing.expiring", "listing.expired" }) {
            assertThat(registry.knows(id)).as(id).isTrue();
        }
    }

    /** BE3-08: every §3.17.4 id is registered, renders in both channels, and reads free of the T-12 words. */
    @Test
    void everyCatalogueTemplateRendersInBothChannels() {
        java.util.regex.Pattern t12 = java.util.regex.Pattern.compile(
                "\\b(webhook|mock|provider|sandbox|stub|payload)s?\\b", java.util.regex.Pattern.CASE_INSENSITIVE);
        Map<String, String> params = new java.util.HashMap<>();
        for (String key : new String[] { "listingTitle", "city", "code", "expiresInMinutes", "matchCount",
                "savedSearchName", "packageName", "currency", "amount", "orderId", "expiresOn", "reason", "outcome",
                "slaHours", "price", "surface", "endsOn", "views", "leads", "field", "url" }) {
            params.put(key, "7");
        }
        for (String id : TemplateRegistry.CATALOGUE) {
            assertThat(registry.knows(id)).as(id).isTrue();
            for (NotificationChannel channel : new NotificationChannel[] { NotificationChannel.EMAIL,
                    NotificationChannel.IN_APP }) {
                RenderedMessage message = registry.render(id, params, channel);
                assertThat(message.fallback()).as(id).isFalse();
                assertThat(message.title() + " " + message.body()).as(id).doesNotContain("{{");
                assertThat(t12.matcher(message.title() + " " + message.body()).find()).as(id).isFalse();
            }
        }
        assertThat(TemplateRegistry.category("saved_search.alert")).isEqualTo(NotificationCategory.ALERTS);
        assertThat(TemplateRegistry.category("saved-search.alert")).isEqualTo(NotificationCategory.ALERTS);
        assertThat(TemplateRegistry.category("auth.password_changed")).isEqualTo(NotificationCategory.SECURITY);
        assertThat(TemplateRegistry.category("listing.expiring")).isEqualTo(NotificationCategory.LISTING_UPDATES);
        assertThat(TemplateRegistry.category("billing.receipt")).isEqualTo(NotificationCategory.TRANSACTIONAL);
        assertThat(TemplateRegistry.category("brand.new-thing")).isEqualTo(NotificationCategory.TRANSACTIONAL);
    }

    /** PM-11: the two listing-lifecycle messages render fully and link to the listing. */
    @Test
    void listingExpiryMessages() {
        Map<String, String> params = Map.of("listingTitle", "2 BHK in Baner", "city", "Pune",
                "expiresOn", "19 Dec 2026", "url", "/dashboard/listings/abc");

        RenderedMessage expiring = registry.render("listing.expiring", params, NotificationChannel.IN_APP);
        assertThat(expiring.title()).isEqualTo("\"2 BHK in Baner\" expires on 19 Dec 2026");
        assertThat(expiring.body()).contains("Refresh").doesNotContain("{{");
        assertThat(expiring.link()).isEqualTo("/dashboard/listings/abc");
        assertThat(expiring.fallback()).isFalse();

        RenderedMessage expired = registry.render("listing.expired", params, NotificationChannel.IN_APP);
        assertThat(expired.title()).isEqualTo("\"2 BHK in Baner\" has expired");
        assertThat(expired.body()).contains("Repost").doesNotContain("{{");
        assertThat(expired.link()).isEqualTo("/dashboard/listings/abc");
    }

    /** API-20: "1 new homes" read wrong; the noun follows the count. */
    @Test
    void savedSearchAlertAgreesWithItsCount() {
        RenderedMessage one = registry.render("saved-search.alert",
                Map.of("matchCount", "1", "savedSearchName", "Koramangala 2BHK"), NotificationChannel.IN_APP);
        assertThat(one.title()).isEqualTo("1 new home for \"Koramangala 2BHK\"");
        assertThat(one.body()).startsWith("1 new listing matches your saved search");

        RenderedMessage three = registry.render("saved-search.alert",
                Map.of("matchCount", "3", "savedSearchName", "Koramangala 2BHK"), NotificationChannel.IN_APP);
        assertThat(three.title()).isEqualTo("3 new homes for \"Koramangala 2BHK\"");
        assertThat(three.body()).startsWith("3 new listings match your saved search");
    }

    @Test
    void pluralFormsFollowTheNamedCount() {
        assertThat(TemplateRegistry.substitute("{{n}} {{n|home|homes}}", Map.of("n", "1"), false))
                .isEqualTo("1 home");
        assertThat(TemplateRegistry.substitute("{{n}} {{n|home|homes}}", Map.of("n", "0"), false))
                .isEqualTo("0 homes");
        // No count, or not a number: the plural, which reads least wrong.
        assertThat(TemplateRegistry.substitute("{{n|home|homes}}", Map.of(), false)).isEqualTo("homes");
    }

    @Test
    void substitutesParameters() {
        RenderedMessage sms = registry.render("otp.login", Map.of("code", "482913", "expiresInMinutes", "10"),
                NotificationChannel.SMS);
        assertThat(sms.body()).startsWith("482913 is your Nivas sign-in code. It expires in 10 minutes.");
        assertThat(sms.fallback()).isFalse();
    }

    @Test
    void toleratesWhitespaceInPlaceholdersAndMissingParameters() {
        assertThat(TemplateRegistry.substitute("Hi {{ name }}, {{missing}}!", Map.of("name", "Asha"), false))
                .isEqualTo("Hi Asha, !");
    }

    @Test
    void escapesParametersInEmailBodiesOnly() {
        Map<String, String> params = Map.of("listingTitle", "<script>alert('x')</script> & co", "city", "Pune");

        RenderedMessage email = registry.render("lead.new", params, NotificationChannel.EMAIL);
        assertThat(email.body())
                .contains("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt; &amp; co")
                .doesNotContain("<script>");
        // The subject is a header, not HTML: not escaped, but cannot break lines.
        assertThat(email.title()).isEqualTo("New enquiry for <script>alert('x')</script> & co");

        RenderedMessage inApp = registry.render("lead.new", params, NotificationChannel.IN_APP);
        assertThat(inApp.body()).contains("<script>alert('x')</script> & co");
    }

    @Test
    void stripsLineBreaksFromTitles() {
        RenderedMessage email = registry.render("billing.receipt",
                Map.of("packageName", "Gold\r\nBcc: victim@example.com"), NotificationChannel.EMAIL);
        assertThat(email.title()).doesNotContain("\n").doesNotContain("\r");
    }

    /** PM-SELLER-06: rupees in Indian format and the invoice number, never the order's UUID. */
    @Test
    void aReceiptShowsRupeesAndTheInvoiceNumberNotTheOrderId() {
        String orderId = "2e25ef75-def9-4657-bae5-d67e82bea36e";
        for (NotificationChannel channel : List.of(NotificationChannel.IN_APP, NotificationChannel.EMAIL)) {
            RenderedMessage receipt = registry.render("billing.receipt", Map.of("orderId", orderId,
                    "invoiceNumber", "NIV/2026-27/000001", "packageName", "Listing pack (25)", "amount", "3499.00",
                    "currency", "INR", "url", "/dashboard/orders/" + orderId), channel);
            assertThat(receipt.body()).isEqualTo("Thank you for your payment of ₹3,499 for Listing pack (25). "
                    + "Reference: invoice NIV/2026-27/000001. Keep this message for your records.");
            assertThat(receipt.title()).isEqualTo("Receipt: Listing pack (25)");
        }

        RenderedMessage paise = registry.render("billing.receipt", Map.of("orderId", orderId, "amountPaise",
                "12500050", "amount", "125000.50", "currency", "INR", "packageName", "Featured"),
                NotificationChannel.IN_APP);
        assertThat(paise.body()).contains("payment of ₹1,25,000.50 for Featured")
                .contains("Reference: your order.").doesNotContain(orderId).doesNotContain("INR");

        RenderedMessage bare = registry.render("billing.receipt", Map.of("packageName", "Featured", "invoiceNumber",
                " "), NotificationChannel.IN_APP);
        assertThat(bare.body()).startsWith("Thank you for your payment for Featured. Reference: your order.");
    }

    @Test
    void doesNotTreatReplacementCharactersSpecially() {
        assertThat(TemplateRegistry.substitute("{{a}}", Map.of("a", "$1 \\ done"), false)).isEqualTo("$1 \\ done");
    }

    @Test
    void unknownTemplatesFallBackToGenericTextWithoutLeakingParameters() {
        RenderedMessage message = registry.render("brand.new-thing", Map.of("secret", "s3cr3t"),
                NotificationChannel.PUSH);
        assertThat(message.fallback()).isTrue();
        assertThat(message.title()).isEqualTo(TemplateRegistry.FALLBACK.title());
        assertThat(message.body()).doesNotContain("s3cr3t");

        assertThat(registry.render(null, null, NotificationChannel.SMS).fallback()).isTrue();
    }

    @Test
    void urlParameterBecomesTheLink() {
        RenderedMessage message = registry.render("saved-search.alert",
                Map.of("matchCount", "3", "savedSearchName", "2 BHK Baner", "url", "https://nivas.example/s/1"),
                NotificationChannel.IN_APP);
        assertThat(message.title()).isEqualTo("3 new homes for \"2 BHK Baner\"");
        assertThat(message.link()).isEqualTo("https://nivas.example/s/1");
    }

    @Test
    void moderationNoticesSayWhatListingServiceAskedAndReportersNeverSeeTheReason() {
        Map<String, String> takedown = Map.of("listingTitle", "2 BHK in Baner", "url", "/dashboard/listings/1",
                "reasonCode", "MISLEADING", "reason", "the photos are of a different flat",
                "policyUrl", "/listing-policy", "appealUrl", "/grievances");
        RenderedMessage seller = registry.render("moderation.takedown", takedown, NotificationChannel.IN_APP);
        assertThat(seller.body()).contains("We removed your listing \"2 BHK in Baner\" because the photos are of a "
                + "different flat.", "listing policy", "appeal");
        assertThat(seller.link()).isEqualTo("/dashboard/listings/1");

        RenderedMessage reporter = registry.render("moderation.report_outcome", Map.of("listingTitle",
                "2 BHK in Baner", "url", "/dashboard/listings/1", "outcome", "ACTION_TAKEN", "outcomeText",
                "Action taken", "reason", "the photos are of a different flat"), NotificationChannel.IN_APP);
        assertThat(reporter.body()).contains("Outcome: Action taken.").doesNotContain("photos")
                .doesNotContain("ACTION_TAKEN");
        assertThat(reporter.link()).as("the seller's dashboard is not the reporter's").isNull();

        RenderedMessage hidden = registry.render("moderation.report_received", Map.of("listingTitle",
                "2 BHK in Baner", "url", "/dashboard/listings/1"), NotificationChannel.IN_APP);
        assertThat(hidden.title()).isEqualTo("\"2 BHK in Baner\" is hidden while we review it");
        assertThat(hidden.link()).isEqualTo("/dashboard/listings/1");
    }

    @Test
    void theRefundGivesMonetizationsReasonAndTheOldIdIsGone() {
        RenderedMessage refund = registry.render("billing.refund_issued", Map.of("orderId", "ord_42",
                "packageName", "Search boost", "amount", "4999.00", "currency", "INR", "reasonCode",
                "slot_unavailable", "reason", "The slot you booked was taken before your payment arrived.",
                "url", "/dashboard/orders/ord_42"), NotificationChannel.IN_APP);
        assertThat(refund.title()).isEqualTo("Refund: Search boost");
        // PM-SELLER-06 (TD): rupees in Indian format and no order id; no invoice number sent → "your order".
        assertThat(refund.body()).isEqualTo("The slot you booked was taken before your payment arrived. Your payment "
                + "of ₹4,999 for Search boost is being refunded in full and should reach you within 5–7 working "
                + "days. Refund for your order.");
        assertThat(refund.link()).isEqualTo("/dashboard/orders/ord_42");
        assertThat(registry.knows("billing.refund")).isFalse();

        // With the refunded payment's invoice number; monetization's reasons have no full stop of their own.
        for (NotificationChannel channel : List.of(NotificationChannel.IN_APP, NotificationChannel.EMAIL)) {
            RenderedMessage cited = registry.render("billing.refund_issued", Map.of("orderId", "ord_42",
                    "invoiceNumber", "NIV/2026-27/000001", "packageName", "Featured", "amount", "125000.50",
                    "currency", "INR", "reason", "The promotion slot was sold while you were paying"), channel);
            assertThat(cited.body()).isEqualTo("The promotion slot was sold while you were paying. Your payment "
                    + "of ₹1,25,000.50 for Featured is being refunded in full and should reach you within 5–7 "
                    + "working days. Refund for invoice NIV/2026-27/000001.");
        }
    }

    @Test
    void otpTemplatesAreSensitive() {
        assertThat(TemplateRegistry.isSensitive("otp.login")).isTrue();
        assertThat(TemplateRegistry.isSensitive("lead.new")).isFalse();
    }
}
