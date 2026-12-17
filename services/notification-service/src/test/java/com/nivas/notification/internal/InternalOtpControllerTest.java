package com.nivas.notification.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;

import com.nivas.notification.delivery.DeliveryDispatcher;
import com.nivas.notification.delivery.DeliveryLog;
import com.nivas.notification.internal.InternalOtpController.OtpSendRequest;
import com.nivas.notification.internal.InternalOtpController.Purpose;
import com.nivas.notification.sms.SmsSender;
import com.nivas.notification.whatsapp.WhatsAppSender;

/** T-10: where SMS counts as disabled, a phone code is refused before anything is recorded or attempted. */
class InternalOtpControllerTest {

    private final DeliveryLog deliveries = mock(DeliveryLog.class);
    private final DeliveryDispatcher dispatcher = mock(DeliveryDispatcher.class);
    private final SmsSender sms = mock(SmsSender.class);
    private final WhatsAppSender whatsApp = mock(WhatsAppSender.class);
    private final InternalOtpController controller = new InternalOtpController(deliveries, dispatcher, sms,
            mock(TransactionTemplate.class), whatsApp);

    @Test
    void aPhoneCodeWhereSmsIsDisabledIsSmsUnavailableAndNothingIsRecorded() {
        when(sms.enabled()).thenReturn(false);

        ResponseEntity<?> answer = controller.send(new OtpSendRequest(Purpose.SIGN_IN, "sms", "+919876543210",
                "482913", "otp:LOGIN:1", 10));

        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(answer.getBody()).asString().contains("sms_unavailable").doesNotContain("482913");
        verifyNoInteractions(deliveries, dispatcher);
    }

    /** BE3-20: WhatsApp off (the default), or without an approved template, is channel_unavailable. */
    @Test
    void aWhatsAppCodeWhileWhatsAppIsOffIsChannelUnavailableAndNothingIsRecorded() {
        when(whatsApp.canSend("otp.sign_in")).thenReturn(false);

        ResponseEntity<?> answer = controller.send(new OtpSendRequest(Purpose.SIGN_IN, "whatsapp", "+919876543210",
                "482913", "otp:LOGIN:2", 10));

        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(answer.getBody()).asString().contains("channel_unavailable").doesNotContain("482913");
        verifyNoInteractions(deliveries, dispatcher);
    }

    @Test
    void eachPurposeHasItsOwnTemplate() {
        assertThat(Purpose.SIGN_IN.template()).isEqualTo("otp.sign_in");
        assertThat(Purpose.VERIFY_PHONE.template()).isEqualTo("otp.verify_phone");
        assertThat(Purpose.LEAD_CONTACT.template()).isEqualTo("otp.lead_contact");
    }

    @Test
    void theRequestNeverPrintsItsCodeOrAddress() {
        assertThat(new OtpSendRequest(Purpose.SIGN_IN, "SMS", "+919876543210", "482913", "otp:LOGIN:1", null)
                .toString()).doesNotContain("482913").doesNotContain("9876543210");
    }
}
