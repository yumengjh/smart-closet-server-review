package com.smartcloset.security;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

public final class ClosetIdentity {
    private ClosetIdentity() {}
    public static String username() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) return null;
        return auth.getName();
    }
    /**
     * The signed-in 鱼搭 account, or null when the request is not made by one (anonymous, or a management-API signature
     * whose principal is not an account and whose getName() is only the principal's toString()).
     */
    public static String accountUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) return null;
        var principal = auth.getPrincipal();
        return principal instanceof String || principal instanceof org.springframework.security.core.userdetails.UserDetails ? auth.getName() : null;
    }
    public static boolean administrator() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }
}
