package com.nivas.otp;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/**
 * Internal only: reachable with a service token, never through the gateway.
 * Callers (identity-service, lead-service) normalise the address first.
 */
@RestController
@RequestMapping("/internal/otp")
@Tag(name = "OTP (internal)")
public class OtpController {

    private final OtpService otpService;

    public OtpController(OtpService otpService) {
        this.otpService = otpService;
    }

    @PostMapping("/send")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Issue a code and hand it to notification delivery")
    public OtpService.Issued send(@Valid @RequestBody SendRequest request) {
        return otpService.issue(request.purpose(), request.address(), request.channel());
    }

    @PostMapping("/verify")
    @Operation(summary = "Check a code; each call spends one attempt")
    public OtpService.Verification verify(@Valid @RequestBody VerifyRequest request) {
        return otpService.verify(request.purpose(), request.address(), request.code());
    }

    public record SendRequest(@NotNull OtpPurpose purpose, @NotBlank String address, String channel) {
    }

    public record VerifyRequest(@NotNull OtpPurpose purpose, @NotBlank String address,
            @NotBlank @Pattern(regexp = "^[0-9]{6}$") String code) {
    }
}
