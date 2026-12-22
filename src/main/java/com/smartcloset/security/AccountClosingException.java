package com.smartcloset.security;

import org.springframework.security.authentication.BadCredentialsException;

/** Correct password for an account whose owner asked to close it: they may still change their mind until {@link #purgeAtMs()}. */
public final class AccountClosingException extends BadCredentialsException {
    private final String username;
    private final long purgeAtMs;
    AccountClosingException(String username, long purgeAtMs) { super("账号或密码不正确。"); this.username = username; this.purgeAtMs = purgeAtMs; }
    public String username() { return username; }
    public long purgeAtMs() { return purgeAtMs; }
}
