package com.nivas.notification.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.nivas.notification.NotificationChannel;

class TemplateRegistryTest {

    private final TemplateRegistry registry = new TemplateRegistry();

    @Test
    void everyTemplateInUseIsKnown() {
        for (String id : new String[] { "otp.login", "otp.sign_in", "otp.verify_phone", "otp.lead_contact",
                "auth.password_reset_email", "auth.password_reset_sms", "lead.new", "lead.contact_revealed",
                "lead.follow-up", "saved-search.alert", "billing.receipt", "billing.refund", "listing.expiring", "listing.expired" }) {
            assertThat(registry.knows(id)).as(id).isTrue();
        }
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
    void otpTemplatesAreSensitive() {
        assertThat(TemplateRegistry.isSensitive("otp.login")).isTrue();
        assertThat(TemplateRegistry.isSensitive("lead.new")).isFalse();
    }
}
