package com.nivas.notification.email;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.nivas.common.SignedTokens;
import com.nivas.notification.template.TemplateRegistry;

class EmailRendererTest {

    /** T-12: words that must never reach a reader. */
    static final Pattern T12 = Pattern.compile("\\b(webhook|mock|provider|sandbox|stub|payload)s?\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern HREF = Pattern.compile("href=\"([^\"]+)\"");
    private static final Pattern IMG = Pattern.compile("<img[^>]*src=\"([^\"]+)\"");
    private static final String SITE = "https://www.nivas.test";
    private static final String COVER = "https://media.nivas.test/l/abc/cover.jpg";

    private final SignedTokens tokens = SignedTokens.withDevSecrets(Clock.systemUTC());
    private final EmailRenderer renderer = new EmailRenderer(new TemplateRegistry(),
            new EmailProperties("smtp", "hello@nivas.test", null, SITE + "/", "12 MG Road, Bengaluru 560001",
                    "https://api.nivas.test"),
            tokens);

    @Test
    void everyCatalogueTemplateRendersCleanlyInBothParts() {
        for (String id : TemplateRegistry.CATALOGUE) {
            EmailContent email = renderer.render(UUID.randomUUID(), id, UUID.randomUUID(), sample());
            assertThat(email.subject()).as(id).isNotBlank().doesNotContain("{{");
            for (String part : List.of(email.html(), email.text())) {
                assertThat(part).as(id).doesNotContain("{{").contains("12 MG Road, Bengaluru 560001")
                        .contains(SITE + "/grievance?").contains(SITE + "/safety?");
                assertThat(T12.matcher(visibleText(part)).find()).as(id + " T-12 words").isFalse();
            }
            Matcher img = IMG.matcher(email.html());
            while (img.find()) {
                assertThat(img.group(1)).as(id + " image").isIn(SITE + "/brand/logo-512.png", COVER);
            }
            Matcher href = HREF.matcher(email.html());
            while (href.find()) {
                String url = href.group(1).replace("&amp;", "&");
                assertThat(url).as(id + " link").startsWith(SITE + "/");
                assertThat(url).as(id + " link").contains("utm_medium=email").doesNotContain("@")
                        .doesNotContain("9876543210");
                for (String param : url.substring(url.indexOf('?') + 1).split("&")) {
                    assertThat(param).as(id + " link parameter").matches("(utm_source|utm_medium|utm_campaign|t|token)=.*");
                }
            }
        }
    }

    @Test
    void listingLinksUseTheRefAndForeignLinksAreDropped() {
        Map<String, String> params = sample();
        params.put("url", "https://evil.test/phish");
        EmailContent email = renderer.render(UUID.randomUUID(), "lead.new", UUID.randomUUID(), params);
        assertThat(email.html()).contains(SITE + "/properties/NV7K2Q9X?utm_source=nivas&amp;utm_medium=email"
                + "&amp;utm_campaign=lead_new").doesNotContain("evil.test");
        assertThat(email.text()).contains(SITE + "/properties/NV7K2Q9X?utm_source=nivas&utm_medium=email");
    }

    @Test
    void userTextIsEscapedInHtml() {
        Map<String, String> params = sample();
        params.put("listingTitle", "<script>alert(1)</script> & co");
        EmailContent email = renderer.render(UUID.randomUUID(), "lead.new", null, params);
        assertThat(email.html()).doesNotContain("<script>").contains("&lt;script&gt;");
        assertThat(email.subject()).isEqualTo("New enquiry for <script>alert(1)</script> & co");
    }

    @Test
    void thePasswordResetLinkIsAbsolute() {
        EmailContent email = renderer.render(UUID.randomUUID(), "auth.password_reset_email", null,
                Map.of("url", "/reset-password?token=abc123", "expiresInMinutes", "30"));
        assertThat(email.text()).contains(SITE + "/reset-password?token=abc123&utm_source=nivas");
        assertThat(email.html()).contains(SITE + "/reset-password?token=abc123&amp;utm_source=nivas");
        assertThat(email.headers()).isEmpty();
    }

    @Test
    void alertsCarryOneClickUnsubscribeAndTransactionalMailDoesNot() {
        Map<String, String> params = sample();
        params.put("unsubscribeToken", "v1.alert-token.sig");
        EmailContent alert = renderer.render(UUID.randomUUID(), "saved_search.alert", UUID.randomUUID(), params);
        assertThat(alert.headers()).containsEntry("List-Unsubscribe",
                "<https://api.nivas.test/api/v1/saved-searches/unsubscribe/one-click?t=v1.alert-token.sig>, "
                        + "<mailto:unsubscribe@nivas.test?subject=unsubscribe>")
                .containsEntry("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");
        assertThat(alert.html()).contains(SITE + "/alerts/unsubscribe?t=v1.alert-token.sig")
                // Review B3-W2-3: real web routes only (/account, public/brand/logo-512.png).
                .contains("href=\"" + SITE + "/account?utm_source=nivas").doesNotContain("/account/notifications")
                .contains("src=\"" + SITE + "/brand/logo-512.png\"").doesNotContain("/logo.png\"");
        // The old id still finds the alert layout and its headers.
        assertThat(renderer.render(UUID.randomUUID(), "saved-search.alert", null, params).headers())
                .containsKey("List-Unsubscribe-Post");

        for (String id : List.of("lead.new", "billing.receipt", "auth.password_changed", "otp.sign_in")) {
            assertThat(renderer.render(UUID.randomUUID(), id, UUID.randomUUID(), sample()).headers()).as(id).isEmpty();
        }
    }

    /** PM-SELLER-06: the receipt email's table and text show rupees and the invoice, never the order id. */
    @Test
    void aReceiptEmailShowsRupeesAndTheInvoiceNumber() {
        String orderId = "2e25ef75-def9-4657-bae5-d67e82bea36e";
        EmailContent email = renderer.render(UUID.randomUUID(), "billing.receipt", UUID.randomUUID(),
                java.util.Map.of("orderId", orderId, "invoiceNumber", "NIV/2026-27/000001", "packageName",
                        "Listing pack (25)", "amount", "125000.50", "currency", "INR", "url",
                        "/dashboard/orders/" + orderId));
        for (String part : List.of(email.html(), email.text())) {
            assertThat(part).contains("₹1,25,000.50").contains("NIV/2026-27/000001")
                    .doesNotContain("INR").doesNotContain("Order reference").doesNotContain("Reference");
            // Only the link to the order carries its id.
            assertThat(part.replace("/dashboard/orders/" + orderId, "")).doesNotContain(orderId);
        }
        assertThat(email.text()).contains("Amount: ₹1,25,000.50\nInvoice: NIV/2026-27/000001\n");

        EmailContent noInvoice = renderer.render(UUID.randomUUID(), "billing.receipt", UUID.randomUUID(),
                java.util.Map.of("orderId", orderId, "packageName", "Featured", "amount", "3499.00",
                        "currency", "INR"));
        for (String part : List.of(noInvoice.html(), noInvoice.text())) {
            assertThat(part).contains("₹3,499").doesNotContain("3,499.00").doesNotContain(orderId)
                    .doesNotContain("Invoice");
        }
        assertThat(noInvoice.text()).contains("Amount: ₹3,499\nReference: your order\n");
        assertThat(noInvoice.html()).contains("Reference</td><td>your order</td>");
    }

    /** PM-SELLER-06 (TD): the refund email cites the refunded payment's invoice and shows rupees. */
    @Test
    void aRefundEmailShowsRupeesAndTheInvoiceNumber() {
        String orderId = "2e25ef75-def9-4657-bae5-d67e82bea36e";
        EmailContent email = renderer.render(UUID.randomUUID(), "billing.refund_issued", UUID.randomUUID(),
                java.util.Map.of("orderId", orderId, "invoiceNumber", "NIV/2026-27/000001", "packageName",
                        "Search boost", "amount", "4999.00", "currency", "INR", "reason",
                        "The promotion slot was sold while you were paying", "url", "/dashboard/orders/" + orderId));
        for (String part : List.of(email.html(), email.text())) {
            assertThat(part).contains("₹4,999").contains("invoice NIV/2026-27/000001")
                    .contains("while you were paying. Your payment").doesNotContain("INR")
                    .doesNotContain("Order reference");
            assertThat(part.replace("/dashboard/orders/" + orderId, "")).doesNotContain(orderId);
        }
        assertThat(email.text()).contains("Refund: ₹4,999\nRefund for: invoice NIV/2026-27/000001\n");

        EmailContent noInvoice = renderer.render(UUID.randomUUID(), "billing.refund_issued", UUID.randomUUID(),
                java.util.Map.of("orderId", orderId, "packageName", "Search boost", "amount", "4999.00",
                        "currency", "INR", "reason", "Your order could not be completed"));
        assertThat(noInvoice.text()).contains("Refund for: your order\n").doesNotContain(orderId);
        assertThat(noInvoice.html()).contains("Refund for</td><td>your order</td>").doesNotContain(orderId);
    }

    @Test
    void listingUpdatesPointAtTheSignedCategoryUnsubscribe() {
        UUID recipient = UUID.randomUUID();
        EmailContent email = renderer.render(UUID.randomUUID(), "listing.expiring", recipient, sample());
        String header = email.headers().get("List-Unsubscribe");
        assertThat(header).startsWith("<https://api.nivas.test/api/v1/notifications/preferences/unsubscribe?t=");
        String token = header.substring(header.indexOf("?t=") + 3, header.indexOf('>'));
        assertThat(tokens.verify(SignedTokens.UNSUBSCRIBE, token)).hasValueSatisfying(claims -> assertThat(claims)
                .containsEntry("c", "LISTING_UPDATES").containsEntry("r", recipient.toString()));
        assertThat(email.headers()).containsEntry("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");
        // BE3-17: the visible link opens the category page with the same token (it POSTs; DEC-16).
        assertThat(email.html()).contains(SITE + "/account/email-preferences?t=" + token);
    }

    @Test
    void withoutAnApiAddressOnlyTheMailtoIsOffered() {
        EmailRenderer noApi = new EmailRenderer(new TemplateRegistry(),
                new EmailProperties("smtp", "hello@nivas.test", null, SITE, null, null), tokens);
        Map<String, String> params = sample();
        params.put("unsubscribeToken", "v1.t.s");
        EmailContent email = noApi.render(UUID.randomUUID(), "saved_search.alert", null, params);
        assertThat(email.headers()).containsOnlyKeys("List-Unsubscribe");
        assertThat(email.headers().get("List-Unsubscribe")).startsWith("<mailto:");
        assertThat(email.text()).contains("Nivas").doesNotContain(" · ");
    }

    @Test
    void sellerLeadAlertsNameTheBuyerShowTheirPhoneAndOpenTheCrm() {
        for (String id : List.of("lead.new", "lead.contact_revealed")) {
            Map<String, String> params = new HashMap<>(Map.of("leadId", UUID.randomUUID().toString(),
                    "listingTitle", "2 BHK in Baner", "city", "Pune", "url", "/dashboard/leads",
                    "leadName", "Meera Iyer", "leadPhone", "+919812300001"));
            EmailContent email = renderer.render(UUID.randomUUID(), id, UUID.randomUUID(), params);
            String crm = SITE + "/dashboard/leads?utm_source=nivas&utm_medium=email&utm_campaign="
                    + id.replace('.', '_');
            for (String part : List.of(email.html(), email.text().replace("&", "&amp;"))) {
                assertThat(part).as(id).contains("Meera Iyer", "+919812300001", "2 BHK in Baner", "Pune",
                        crm.replace("&", "&amp;"), "Open your leads");
            }
            // Transactional: no unsubscribe header, nothing else to click but the site.
            assertThat(email.headers()).as(id).doesNotContainKey("List-Unsubscribe");
        }
        Map<String, String> anonymous = new HashMap<>(Map.of("listingTitle", "2 BHK in Baner",
                "url", "/dashboard/leads"));
        assertThat(renderer.render(UUID.randomUUID(), "lead.contact_revealed", null, anonymous).text())
                .contains("A signed-in buyer, whose phone number is verified").doesNotContain("Their phone");
    }

    /**
     * BE3-10: the parameters engagement's {@code AlertComposer} sends (same keys,
     * same shapes) become six cards, "See all N matches" on /search, and
     * "Manage alerts", all on the site with UTMs, plus one-click unsubscribe.
     */
    @Test
    void aSavedSearchAlertShowsSixCardsSeeAllAndManage() {
        Map<String, String> params = new HashMap<>(Map.of("savedSearchName", "2 BHK rent Bengaluru",
                "matchCount", "7", "totalCount", "23", "url", "/saved-searches", "manageUrl", "/saved-searches",
                "searchUrl", "/search?city=Bengaluru&listingType=RENT&bedrooms=2&maxPrice=45000",
                "unsubscribeToken", "v1.tok.sig", "frequency", "DAILY"));
        for (int i = 0; i < 7; i++) {
            params.put("homes." + i + ".ref", "NV" + i + "AAAAAA");
            params.put("homes." + i + ".title", "Home " + i);
            params.put("homes." + i + ".price", "₹42,000/month");
            params.put("homes." + i + ".bedrooms", "2 BHK");
            params.put("homes." + i + ".locality", "Indiranagar, Bengaluru");
            params.put("homes." + i + ".badge", i == 1 ? "Price reduced" : "New");
            params.put("homes." + i + ".imageUrl", i == 2 ? COVER + "?sig=1" : COVER);
        }

        EmailContent email = renderer.render(UUID.randomUUID(), "saved_search.alert", UUID.randomUUID(), params);

        assertThat(email.subject()).isEqualTo("7 new homes for \"2 BHK rent Bengaluru\"");
        for (int i = 0; i < 6; i++) {
            assertThat(email.html()).contains("Home " + i, SITE + "/properties/NV" + i
                    + "AAAAAA?utm_source=nivas&amp;utm_medium=email&amp;utm_campaign=saved_search_alert");
        }
        assertThat(email.html()).doesNotContain("Home 6").contains("Price reduced", "₹42,000/month",
                "Indiranagar, Bengaluru", "See all 23 matches", "Manage alerts",
                SITE + "/search?city=Bengaluru&amp;listingType=RENT&amp;bedrooms=2&amp;maxPrice=45000&amp;utm_source=nivas",
                SITE + "/saved-searches?utm_source=nivas", SITE + "/alerts/unsubscribe?t=v1.tok.sig")
                .doesNotContain(COVER + "?sig=1");
        assertThat(email.text()).contains("[Price reduced] Home 1", "See all 23 matches: " + SITE + "/search?city=",
                "Manage alerts: " + SITE + "/saved-searches?").doesNotContain("Home 6");
        assertThat(email.headers().get("List-Unsubscribe"))
                .startsWith("<https://api.nivas.test/api/v1/saved-searches/unsubscribe/one-click?t=v1.tok.sig>");
        Matcher img = IMG.matcher(email.html());
        while (img.find()) {
            assertThat(img.group(1)).isIn(SITE + "/brand/logo-512.png", COVER);
        }
        Matcher href = HREF.matcher(email.html());
        while (href.find()) {
            assertThat(href.group(1)).startsWith(SITE + "/").contains("utm_medium=email");
        }
    }

    @Test
    void anAlertSponsorFollowsTheMatchesLabelledPromotedAndLinksThroughTheClickRedirect() {
        Map<String, String> params = new HashMap<>(Map.of("savedSearchName", "2 BHK rent Bengaluru",
                "matchCount", "1", "url", "/saved-searches", "unsubscribeToken", "v1.tok.sig",
                "homes.0.ref", "NVMATCH01", "homes.0.title", "Matched home", "homes.0.price", "₹42,000/month"));
        params.putAll(Map.of("promotion.surface", "ALERT_EMAIL", "promotion.placementId", UUID.randomUUID().toString(),
                "promotion.listingId", UUID.randomUUID().toString(), "promotion.emailToken", "v1.p1email.sig",
                "promotion.inAppToken", "v1.p1inapp.sig", "promotion.title", "Sponsored 2 BHK in Koramangala",
                "promotion.priceText", "₹44,000/month", "promotion.bedrooms", "2", "promotion.localityName",
                "Koramangala", "promotion.city", "Bengaluru"));
        params.put("promotion.coverImageUrl", COVER);

        EmailContent email = renderer.render(UUID.randomUUID(), "saved_search.alert", UUID.randomUUID(), params);

        assertThat(email.html()).contains("Promoted", "Sponsored 2 BHK in Koramangala", "₹44,000/month",
                "2 BHK", "Koramangala, Bengaluru", "href=\"" + SITE + "/r/v1.p1email.sig\"")
                .doesNotContain("v1.p1inapp.sig");
        assertThat(email.html().indexOf("Promoted")).as("after the matched homes")
                .isGreaterThan(email.html().indexOf("Matched home"));
        assertThat(email.text()).contains("[Promoted] Sponsored 2 BHK in Koramangala", SITE + "/r/v1.p1email.sig");
        assertThat(email.text().indexOf("[Promoted]")).isGreaterThan(email.text().indexOf("Matched home"));

        params.keySet().removeIf(key -> key.startsWith("promotion."));
        EmailContent plain = renderer.render(UUID.randomUUID(), "saved_search.alert", UUID.randomUUID(), params);
        assertThat(plain.html()).doesNotContain("Promoted").doesNotContain("/r/");
        assertThat(plain.text()).doesNotContain("Promoted");
    }

    static Map<String, String> sample() {
        Map<String, String> params = new HashMap<>();
        for (String key : List.of("listingTitle", "city", "code", "expiresInMinutes", "matchCount", "savedSearchName",
                "packageName", "currency", "amount", "orderId", "expiresOn", "reason", "outcome", "slaHours", "price",
                "surface", "endsOn", "views", "leads", "field", "note", "leadName")) {
            params.put(key, "x");
        }
        params.put("listingTitle", "2 BHK in Baner");
        params.put("city", "Pune");
        params.put("code", "482913");
        params.put("expiresInMinutes", "10");
        params.put("matchCount", "3");
        params.put("ref", "NV7K2Q9X");
        params.put("url", "/dashboard/leads");
        params.put("coverImageUrl", COVER);
        return params;
    }

    /** Text a reader sees: tags and attribute values removed. */
    static String visibleText(String part) {
        return part.replaceAll("(?s)<head>.*?</head>", " ").replaceAll("<[^>]+>", " ");
    }
}
