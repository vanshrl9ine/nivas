package com.nivas.savedsearch;

import java.math.BigDecimal;
import java.util.UUID;

/** One listing named in an alert: just enough for the message to be worth opening. */
public record AlertMatch(UUID listingId, String title, BigDecimal price, String localityName, String city) {
}
