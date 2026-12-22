package com.smartcloset.security;

import java.security.SecureRandom;
import java.util.List;

/**
 * Built-in account avatars (design 2026-12-22 §3). The server only knows the keys; the drawings live in the frontends.
 * New accounts get a random one. Accounts without a stored key get a stable one derived from the username.
 */
public final class AccountAvatars {
    /** Never reorder or shorten: {@link #resolve} maps accounts without a stored key onto exactly these. */
    private static final List<String> INITIAL = List.of("crop", "bob", "pink", "twin", "curl", "specs", "bucket", "beret", "bun", "phones", "long", "silver");
    /** Everything a user may pick; avatars added later go here only. */
    public static final List<String> KEYS = INITIAL;
    private static final SecureRandom RANDOM = new SecureRandom();
    private AccountAvatars() {}

    public static String random() { return KEYS.get(RANDOM.nextInt(KEYS.size())); }
    public static String resolve(String stored, String username) {
        return stored != null && KEYS.contains(stored) ? stored : INITIAL.get(Math.floorMod(username.hashCode(), INITIAL.size()));
    }
}
