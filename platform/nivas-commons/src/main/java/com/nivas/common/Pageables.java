package com.nivas.common;

import java.util.Set;
import java.util.TreeSet;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import com.nivas.common.exception.InvalidParameterException;

/**
 * Checks a client's page request against what a list endpoint allows, so a
 * page is never silently larger than asked and its order is always total
 * (TD-R17): a {@code size} above the maximum is a 400 rather than quietly
 * capped, a {@code sort} on any other property is a 400, and a tie-break
 * order is appended when the client's sort does not already include it, so
 * rows with equal sort keys never repeat or vanish between pages.
 */
public final class Pageables {

    private Pageables() {
    }

    /**
     * @param maxSize  the largest {@code size} accepted
     * @param sortable the properties a client may sort by
     * @param tieBreak appended unless the sort already names its property
     * @throws InvalidParameterException (400 {@code invalid_parameter}) on a
     *         size above {@code maxSize} or a sort property not in {@code sortable}
     */
    public static Pageable checked(Pageable pageable, int maxSize, Set<String> sortable, Sort.Order tieBreak) {
        if (pageable.isUnpaged()) {
            return pageable;
        }
        if (pageable.getPageSize() > maxSize) {
            throw new InvalidParameterException("size must be at most " + maxSize);
        }
        Sort sort = pageable.getSort();
        for (Sort.Order order : sort) {
            if (!sortable.contains(order.getProperty())) {
                throw new InvalidParameterException("Cannot sort by '" + order.getProperty()
                        + "'; sort by one of " + String.join(", ", new TreeSet<>(sortable)));
            }
        }
        if (sort.getOrderFor(tieBreak.getProperty()) == null) {
            sort = sort.and(Sort.by(tieBreak));
        }
        return PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), sort);
    }
}
