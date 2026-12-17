package com.nivas.common;

import java.util.Locale;

/**
 * The platform's environment name, {@code NIVAS_ENV}: {@code local}, {@code ci},
 * {@code test}, {@code staging}, {@code production}. One rule for every check
 * that behaves differently by environment.
 *
 * <p>Only {@code local}, {@code ci} and {@code test} are development
 * environments, where built-in {@code dev-only} secrets may stand in for unset
 * ones (B1-W1-10, the same rule as T-10). Every other value, an unset
 * {@code NIVAS_ENV} included, is treated as a real environment.
 */
public final class NivasEnvironment {

    /** The variable that names the environment. */
    public static final String VARIABLE = "NIVAS_ENV";

    private NivasEnvironment() {
    }

    /** The development environments, lower case. */
    public static final java.util.Set<String> DEVELOPMENT = java.util.Set.of("local", "ci", "test");

    /** {@code local}, {@code ci} or {@code test}, trimmed, in any case; unset is not development. */
    public static boolean isDevelopment(String nivasEnv) {
        return nivasEnv != null && DEVELOPMENT.contains(nivasEnv.trim().toLowerCase(Locale.ROOT));
    }

    /** How to name the value in a message: the value, or "unset". */
    public static String describe(String nivasEnv) {
        return nivasEnv == null || nivasEnv.isBlank() ? "unset" : nivasEnv.trim();
    }

    /** {@code production}, trimmed, in any case; unset or anything else is not production. */
    public static boolean isProduction(String nivasEnv) {
        return nivasEnv != null && "production".equals(nivasEnv.trim().toLowerCase(Locale.ROOT));
    }
}
