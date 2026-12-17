package com.nivas.billing.details;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.billing.InvalidParameterException;
import com.nivas.billing.details.BillingDetailsController.BillingDetailsRequest;
import com.nivas.billing.invoice.GstStates;

/**
 * Saves and reads a buyer's billing details.
 *
 * <p>A GSTIN is checked for format, a known state and its check character, and
 * then decides the state: the body's {@code stateCode} is only used for a
 * buyer without one. A GSTIN is never upper-cased for the buyer; a lower-case
 * one is refused like any other typing slip, so what is printed is what they
 * typed. Whatever is saved applies to the next invoice; issued ones keep what
 * they were issued with.
 */
@Service
public class BillingDetailsService {

    private final BillingDetailsRepository repository;

    public BillingDetailsService(BillingDetailsRepository repository) {
        this.repository = repository;
    }

    @Transactional(readOnly = true)
    public Optional<BillingDetails> find(UUID userId) {
        return repository.find(userId);
    }

    @Transactional
    public BillingDetails save(UUID userId, BillingDetailsRequest request) {
        String gstin = blankToNull(request.gstin());
        String stateCode;
        if (gstin != null) {
            if (!Gstin.isValid(gstin)) {
                throw new InvalidGstinException();
            }
            stateCode = Gstin.stateCode(gstin);
        } else {
            stateCode = blankToNull(request.stateCode());
            if (stateCode == null || !GstStates.isKnown(stateCode)) {
                throw new InvalidParameterException("stateCode must be a GST state code, e.g. 29 for Karnataka");
            }
        }
        BillingDetails details = new BillingDetails(userId, request.legalName().trim(), gstin,
                request.addressLine1().trim(), blankToNull(request.addressLine2()), request.city().trim(), stateCode,
                request.pincode().trim());
        repository.save(details);
        return details;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
