package com.smartcloset.eta;

import java.util.Optional;

/**
 * Operations whose wait the app estimates (design 2026-12-03 等待时间预估 §3.1). Each has a standard and a premium tier
 * ({@link com.smartcloset.models.ModelTier}); the built-in seconds apply until an administrator computes or enters a value.
 */
public enum WaitKind {
    RENDER_OOTD(60, 120, false),
    RENDER_BASELINE(60, 120, false),
    CREATION(60, 120, false),
    REALTIME_START(15, 20, true);

    public static final String STANDARD = "STANDARD", PREMIUM = "PREMIUM";
    private final int standardSeconds, premiumSeconds;
    private final boolean reportable;

    WaitKind(int standardSeconds, int premiumSeconds, boolean reportable) {
        this.standardSeconds = standardSeconds; this.premiumSeconds = premiumSeconds; this.reportable = reportable;
    }

    public int defaultSeconds(String tier) { return PREMIUM.equals(tier) ? premiumSeconds : standardSeconds; }
    /** Only browser-measured kinds may be reported through {@code POST /api/timings}; renders are timed by the server. */
    public boolean reportable() { return reportable; }

    /** The kind of an image_render_job purpose, if renders of that purpose are estimated. */
    public static Optional<WaitKind> ofRenderPurpose(String purpose) {
        if (purpose == null) return Optional.empty();
        return switch (purpose) {
            case "OOTD" -> Optional.of(RENDER_OOTD);
            case "BASELINE" -> Optional.of(RENDER_BASELINE);
            case "ART_CREATION" -> Optional.of(CREATION);
            default -> Optional.empty();
        };
    }

    public static Optional<WaitKind> parse(String value) {
        if (value == null) return Optional.empty();
        try { return Optional.of(valueOf(value)); } catch (IllegalArgumentException e) { return Optional.empty(); }
    }

    public static boolean tier(String value) { return STANDARD.equals(value) || PREMIUM.equals(value); }
}
