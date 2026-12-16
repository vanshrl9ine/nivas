package com.nivas.notification.sms;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.nivas.notification.template.OtpMasking;

/**
 * The default: writes the message to the log instead of sending it. Codes are
 * masked unless {@code NIVAS_LOG_OTP_CODES=true} (local development only, where
 * the log is the only way to read a code). The number is always masked.
 */
public class LoggingSmsGateway implements SmsGateway {

    private static final Logger log = LoggerFactory.getLogger(LoggingSmsGateway.class);

    private final boolean logOtpCodes;

    public LoggingSmsGateway(boolean logOtpCodes) {
        this.logOtpCodes = logOtpCodes;
    }

    @Override
    public SmsResult send(SmsRequest request) {
        log.info("[SMS] delivery={} dltTemplate={} to={} body=\"{}\"", request.deliveryId(), request.dltTemplateId(),
                OtpMasking.maskAddress(request.toE164()), logOtpCodes ? request.text() : request.maskedText());
        return new SmsResult(null, "LOGGED");
    }

    @Override
    public String name() {
        return SmsProperties.LOGGING;
    }
}
