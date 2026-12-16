package com.nivas.notification.sms;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.nivas.notification.sms.SmsTemplates.SmsTemplate;

/**
 * Pins every SMS text exactly as registered on the DLT portal. A failure here
 * means a registered text changed: register the new text (and its new DLT
 * template id) with the operator first, then update this test and
 * {@code NIVAS_SMS_DLT_TEMPLATE_IDS} together.
 */
class SmsTemplateTextTest {

    private static final Map<String, String> REGISTERED = new LinkedHashMap<>();

    static {
        REGISTERED.put("otp.sign_in", "{#var#} is your Nivas sign-in code. It expires in {#var#} minutes. "
                + "Do not share it with anyone. - Nivas");
        REGISTERED.put("otp.verify_phone", "{#var#} is your code to confirm this number on Nivas. "
                + "It expires in {#var#} minutes. Do not share it with anyone. - Nivas");
        REGISTERED.put("otp.lead_contact", "{#var#} is your Nivas code to contact the seller. "
                + "It expires in {#var#} minutes. Do not share it with anyone. - Nivas");
        REGISTERED.put("auth.password_reset_sms", "{#var#} is your Nivas password reset code. "
                + "It expires in {#var#} minutes. If you did not ask for it, ignore this message. - Nivas");
        REGISTERED.put("lead.new", "New enquiry on Nivas for {#var#} in {#var#}. "
                + "Open your leads on Nivas to respond. - Nivas");
        REGISTERED.put("lead.contact_revealed", "A signed-in buyer viewed your number for {#var#} in {#var#} "
                + "on Nivas. Expect a call. - Nivas");
    }

    @Test
    void everyRegisteredTextIsPinned() {
        assertThat(SmsTemplates.TEMPLATES.keySet()).containsExactlyInAnyOrderElementsOf(REGISTERED.keySet());
        REGISTERED.forEach((id, text) -> assertThat(SmsTemplates.TEMPLATES.get(id).text()).as(id).isEqualTo(text));
    }

    @Test
    void everyVariableHasExactlyOneParameter() {
        SmsTemplates.TEMPLATES.forEach((id, template) -> {
            int vars = template.text().split("\\{#var#}", -1).length - 1;
            assertThat(template.params()).as(id).hasSize(vars);
        });
    }

    /** Plain GSM-7 only: one character outside it makes a Unicode SMS at more than twice the cost. */
    @Test
    void everyTextIsPlainAscii() {
        SmsTemplates.TEMPLATES.forEach((id, template) ->
                assertThat(template.text()).as(id).matches("[\\x20-\\x7E]+"));
    }

    @Test
    void rendersTheCodeIntoTheRegisteredText() {
        SmsTemplate signIn = SmsTemplates.find("otp.sign_in").orElseThrow();
        assertThat(SmsTemplates.render(signIn, Map.of("code", "482913", "expiresInMinutes", "10")))
                .isEqualTo("482913 is your Nivas sign-in code. It expires in 10 minutes. "
                        + "Do not share it with anyone. - Nivas");
        assertThat(SmsTemplates.renderMasked(signIn, Map.of("code", "482913", "expiresInMinutes", "10")))
                .doesNotContain("482913")
                .endsWith("It expires in 10 minutes. Do not share it with anyone. - Nivas");
    }

    @Test
    void theOldSignInIdMeansTheRegisteredOne() {
        assertThat(SmsTemplates.canonical("otp.login")).isEqualTo("otp.sign_in");
        assertThat(SmsTemplates.find("otp.login")).containsSame(SmsTemplates.TEMPLATES.get("otp.sign_in"));
        assertThat(SmsTemplates.find("lead.follow-up")).isEmpty();
        assertThat(SmsTemplates.find(null)).isEmpty();
    }

    @Test
    void variablesAreSingleLineAndCutToThirtyCharacters() {
        SmsTemplate lead = SmsTemplates.find("lead.new").orElseThrow();
        String text = SmsTemplates.render(lead, Map.of(
                "listingTitle", "Spacious 3 BHK apartment\nwith\tterrace garden and parking",
                "city", "Pune"));
        assertThat(text).isEqualTo("New enquiry on Nivas for Spacious 3 BHK apartment with in Pune. "
                + "Open your leads on Nivas to respond. - Nivas");
        assertThat(SmsTemplates.variable("Spacious 3 BHK apartment with terrace")).hasSize(29);
        assertThat(SmsTemplates.variable(null)).isEmpty();
        assertThat(SmsTemplates.render(lead, Map.of("listingTitle", "2 BHK"))).contains("for 2 BHK in .");
    }

    @Test
    void parametersAreFilledInTheirOrderNotTheMapOrder() {
        SmsTemplate custom = new SmsTemplate("{#var#} then {#var#}", List.of("second", "first"));
        assertThat(SmsTemplates.render(custom, Map.of("first", "1", "second", "2"))).isEqualTo("2 then 1");
    }
}
