package com.smartcloset.announcement;

/**
 * Who an announcement is being judged for (design 4.5). Conditions ask only for what they need; the implementation looks it up on
 * demand, so adding a condition later is adding a getter here, never a change to the table, the API or the front end.
 */
public interface AudienceSubject {
    boolean signedIn();
    String username();
    long nowMs();
    /** Registration time of the account, or null for a signed-out visitor. */
    Long registeredAtMs();
    /** MOBILE, DESKTOP, PWA, APP or UNKNOWN. */
    String platform();
    /** The reported web version, or null when absent or malformed. */
    String webVersion();
    /** Whether the account holds an active entitlement; null while billing is off (the condition is then ignored). */
    Boolean entitled();
}
