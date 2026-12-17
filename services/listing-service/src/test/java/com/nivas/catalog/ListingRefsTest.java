package com.nivas.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ListingRefsTest {

    @Test
    @DisplayName("refs are 8 characters of lower-case Crockford base32")
    void format() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 20_000; i++) {
            String ref = ListingRefs.random();
            assertThat(ref).matches("^[0-9abcdefghjkmnpqrstvwxyz]{8}$");
            assertThat(ListingRefs.isRef(ref)).isTrue();
            seen.add(ref);
        }
        // 40 random bits: 20,000 draws all differ.
        assertThat(seen).hasSize(20_000);
        assertThat(String.join("", seen)).doesNotContain("i").doesNotContain("l").doesNotContain("o")
                .doesNotContain("u");
    }

    @Test
    @DisplayName("isRef rejects anything else")
    void isRef() {
        assertThat(ListingRefs.isRef("k7m2x9qa")).isTrue();
        assertThat(ListingRefs.isRef("K7M2X9QA")).isFalse();
        assertThat(ListingRefs.isRef("k7m2x9q")).isFalse();
        assertThat(ListingRefs.isRef("k7m2x9qal")).isFalse();
        assertThat(ListingRefs.isRef("k7m2x9ql")).isFalse();
        assertThat(ListingRefs.isRef(null)).isFalse();
    }

    @Test
    @DisplayName("a taken ref is retried, up to three attempts")
    void retries() {
        AtomicInteger asked = new AtomicInteger();
        String ref = ListingRefs.unused(candidate -> asked.incrementAndGet() < 3, new Random(7));
        assertThat(asked).hasValue(3);
        assertThat(ListingRefs.isRef(ref)).isTrue();

        AtomicInteger always = new AtomicInteger();
        assertThatThrownBy(() -> ListingRefs.unused(candidate -> always.incrementAndGet() > 0, new Random(7)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(always).hasValue(3);
    }
}
