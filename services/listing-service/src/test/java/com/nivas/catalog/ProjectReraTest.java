package com.nivas.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.nivas.common.exception.ValidationException;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;

class ProjectReraTest {

    @Test
    void codesAndNamesInAnyCaseNameTheStates() {
        ProjectRera rule = new ProjectRera(List.of("mh", " Karnataka ", "TS", "", "Nowhere Land"));

        assertThat(rule.required(ListingType.SALE, PossessionStatus.UNDER_CONSTRUCTION, "Maharashtra")).isTrue();
        assertThat(rule.required(ListingType.SALE, PossessionStatus.UNDER_CONSTRUCTION, "karnataka")).isTrue();
        assertThat(rule.required(ListingType.SALE, PossessionStatus.UNDER_CONSTRUCTION, "Telangana")).isTrue();
        assertThat(rule.required(ListingType.SALE, PossessionStatus.UNDER_CONSTRUCTION, "Nowhere Land")).isTrue();
        assertThat(rule.required(ListingType.SALE, PossessionStatus.UNDER_CONSTRUCTION, "Delhi")).isFalse();
    }

    @Test
    void onlyUnderConstructionSalesNeedIt() {
        ProjectRera rule = new ProjectRera(List.of("MH"));

        assertThat(rule.required(ListingType.RENT, PossessionStatus.UNDER_CONSTRUCTION, "Maharashtra")).isFalse();
        assertThat(rule.required(ListingType.SALE, PossessionStatus.READY_TO_MOVE, "Maharashtra")).isFalse();
        assertThat(rule.required(ListingType.SALE, PossessionStatus.UNDER_CONSTRUCTION, null)).isFalse();
    }

    @Test
    void anEmptyListAsksNoOne() {
        ProjectRera rule = new ProjectRera(List.of());

        assertThat(rule.required(ListingType.SALE, PossessionStatus.UNDER_CONSTRUCTION, "Maharashtra")).isFalse();
        assertThat(new ProjectRera(null).required(ListingType.SALE, PossessionStatus.UNDER_CONSTRUCTION,
                "Maharashtra")).isFalse();
    }

    @Test
    void aMissingIdIsAFieldError() {
        ProjectRera rule = new ProjectRera(List.of("MH"));

        assertThatThrownBy(() -> rule.require(ListingType.SALE, PossessionStatus.UNDER_CONSTRUCTION, "Maharashtra",
                " "))
                .isInstanceOfSatisfying(ValidationException.class, e -> assertThat(e.getErrors())
                        .singleElement().satisfies(error -> {
                            assertThat(error.field()).isEqualTo("reraId");
                            assertThat(error.code()).isEqualTo(ProjectRera.CODE);
                        }));
        assertThatCode(() -> rule.require(ListingType.SALE, PossessionStatus.UNDER_CONSTRUCTION, "Maharashtra",
                "P51800012345")).doesNotThrowAnyException();
    }
}
