package com.nivas.internal;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.admin.UserRepublisher;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/** Service-token only: the platform guards {@code /internal/**}; the gateway never routes it. */
@RestController
@RequestMapping("/internal/users")
@Tag(name = "Internal: accounts")
public class InternalUserController {

    private final UserRepublisher republisher;

    public InternalUserController(UserRepublisher republisher) {
        this.republisher = republisher;
    }

    @PostMapping("/republish")
    @Operation(summary = "Re-send every account on nivas.user.v1 so replicas fill on an existing database")
    public UserRepublisher.Result republish(Authentication caller) {
        return republisher.republishAll(caller == null ? "service" : "service " + caller.getName());
    }
}
