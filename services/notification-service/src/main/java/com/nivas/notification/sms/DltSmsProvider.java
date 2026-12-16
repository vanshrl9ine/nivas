package com.nivas.notification.sms;

import org.springframework.stereotype.Component;

import com.nivas.notification.NotificationChannel;
import com.nivas.notification.delivery.DeliveryLog;
import com.nivas.notification.provider.NotificationProvider;
import com.nivas.notification.provider.OutgoingMessage;
import com.nivas.notification.provider.PermanentDeliveryException;
import com.nivas.notification.sms.SmsGateway.Kind;
import com.nivas.notification.sms.SmsGateway.SmsResult;
import com.nivas.notification.sms.SmsSender.SmsRefused;

/**
 * The SMS channel of the delivery pipeline (transactional SMS such as
 * {@code lead.new}, and SMS sent through the queue rather than the synchronous
 * OTP endpoint).
 *
 * <p>Refusals that waiting cannot fix (SMS disabled here, unregistered template,
 * not a mobile number, provider rejected the request, per-number cap) end the
 * delivery; a provider outage or the platform cap is retried on the pipeline's
 * schedule.
 */
@Component
public class DltSmsProvider implements NotificationProvider {

    private final SmsSender sender;
    private final DeliveryLog deliveries;

    public DltSmsProvider(SmsSender sender, DeliveryLog deliveries) {
        this.sender = sender;
        this.deliveries = deliveries;
    }

    @Override
    public NotificationChannel channel() {
        return NotificationChannel.SMS;
    }

    @Override
    public void send(OutgoingMessage out) {
        Kind kind = out.template() != null && out.template().startsWith("otp.") ? Kind.OTP : Kind.TRANSACTIONAL;
        try {
            SmsResult result = sender.send(out.deliveryId(), out.template(), out.address(), out.params(), kind);
            deliveries.recordProviderAccepted(out.deliveryId(), result.providerMessageId(), result.providerStatus());
        } catch (SmsRefused refused) {
            switch (refused.reason()) {
                case PROVIDER_FAILED, PLATFORM_CAP -> throw new IllegalStateException(
                        "SMS not sent (" + refused.reason() + ")");
                default -> throw new PermanentDeliveryException("SMS not sent (" + refused.reason() + ")");
            }
        }
    }
}
