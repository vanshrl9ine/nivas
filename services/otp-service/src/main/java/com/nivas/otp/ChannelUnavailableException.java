package com.nivas.otp;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/** Codes cannot be sent on the channel asked for here: WhatsApp while it is switched off (BE3-20). */
public class ChannelUnavailableException extends ApiException {

    public ChannelUnavailableException() {
        super(HttpStatus.BAD_REQUEST, "channel_unavailable", "Codes cannot be sent on this channel. Use SMS.");
    }
}
