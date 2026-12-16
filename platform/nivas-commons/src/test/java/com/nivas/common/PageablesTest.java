package com.nivas.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import com.nivas.common.exception.ApiException;

class PageablesTest {

    private static final Set<String> SORTABLE = Set.of("updatedAt", "price", "id");
    private static final Sort.Order TIE = Sort.Order.desc("id");

    @Test
    void appendsTheTieBreakWhenMissing() {
        Pageable checked = Pageables.checked(PageRequest.of(2, 7, Sort.by(Sort.Order.desc("updatedAt"))), 100,
                SORTABLE, TIE);
        assertThat(checked.getPageNumber()).isEqualTo(2);
        assertThat(checked.getPageSize()).isEqualTo(7);
        assertThat(checked.getSort()).containsExactly(Sort.Order.desc("updatedAt"), Sort.Order.desc("id"));
    }

    @Test
    void keepsTheClientsOwnIdOrder() {
        Pageable checked = Pageables.checked(
                PageRequest.of(0, 20, Sort.by(Sort.Order.desc("updatedAt"), Sort.Order.asc("id"))), 100, SORTABLE,
                TIE);
        assertThat(checked.getSort()).containsExactly(Sort.Order.desc("updatedAt"), Sort.Order.asc("id"));
    }

    @Test
    void anUnsortedRequestGetsTheTieBreak() {
        assertThat(Pageables.checked(PageRequest.of(0, 100), 100, SORTABLE, TIE).getSort())
                .containsExactly(Sort.Order.desc("id"));
    }

    @Test
    void refusesALargePage() {
        assertThatThrownBy(() -> Pageables.checked(PageRequest.of(0, 101), 100, SORTABLE, TIE))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo("invalid_parameter");
                    assertThat(e.getStatus().value()).isEqualTo(400);
                    assertThat(e.getMessage()).contains("100");
                });
    }

    @Test
    void refusesAnUnknownSort() {
        assertThatThrownBy(() -> Pageables.checked(PageRequest.of(0, 10, Sort.by("ownerId")), 100, SORTABLE, TIE))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo("invalid_parameter");
                    assertThat(e.getMessage()).contains("ownerId").contains("id, price, updatedAt");
                });
    }

    @Test
    void unpagedIsLeftAlone() {
        assertThat(Pageables.checked(Pageable.unpaged(), 100, SORTABLE, TIE).isUnpaged()).isTrue();
    }
}
