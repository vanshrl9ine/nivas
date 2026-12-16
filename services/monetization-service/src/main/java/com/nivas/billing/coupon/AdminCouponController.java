package com.nivas.billing.coupon;

import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.billing.coupon.CouponDtos.CouponResponse;
import com.nivas.billing.coupon.CouponDtos.CreateCouponRequest;
import com.nivas.common.PageResponse;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

/** ADMIN only: the shared security chain guards {@code /api/v1/admin/**}. */
@RestController
@RequestMapping("/api/v1/admin/coupons")
@Tag(name = "Coupons (admin)")
public class AdminCouponController {

    private final CouponService coupons;

    public AdminCouponController(CouponService coupons) {
        this.coupons = coupons;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create a coupon")
    public CouponResponse create(@Valid @RequestBody CreateCouponRequest request) {
        return coupons.create(request);
    }

    @GetMapping
    @Operation(summary = "Coupons, newest first, with how often each has been used")
    public PageResponse<CouponResponse> list(@PageableDefault(size = 50) Pageable pageable) {
        return coupons.list(pageable);
    }

    @PostMapping("/{id}/deactivate")
    @Operation(summary = "Stop a coupon being redeemed from now on")
    public CouponResponse deactivate(@PathVariable UUID id) {
        return coupons.deactivate(id);
    }
}
