package com.nivas.common;

import java.util.Locale;

/**
 * The platform's environment name, {@code NIVAS_ENV}: {@code local} (or unset),
 * {@code ci}, {@code staging}, {@code production}. One rule for every check
 * that behaves differently in production.
 */
public final class NivasEnvironment {

    /** The variable that names the environment. */
    public static final String VARIABLE = "NIVAS_ENV";

    private NivasEnvironment() {
    }

    /** {@code production}, trimmed, in any case; unset or anything else is not production. */
    public static boolean isProduction(String nivasEnv) {
        return nivasEnv != null && "production".equals(nivasEnv.trim().toLowerCase(Locale.ROOT));
    }
}
