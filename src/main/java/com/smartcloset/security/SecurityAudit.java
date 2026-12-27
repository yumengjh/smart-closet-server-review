package com.smartcloset.security;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.http.server.PathContainer;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.pattern.PathPattern;

/**
 * Writes the security events that have no account behind them yet (failed logins, lockouts, denied access) into
 * {@code account_event} (design docs/design/2026-10-29-安全审计视图设计.md). Never stores passwords, invite codes, IP addresses,
 * user agents or request bodies; a typed login name is kept only as a one-way key, because people sometimes type the password there.
 * Recording must never break the request, so every failure here is swallowed and counted in the application log.
 */
@Component
public class SecurityAudit {
    private static final Logger log = LoggerFactory.getLogger(SecurityAudit.class);
    /** Same action seen again for the same subject and detail inside this window is written once (flood guard). */
    static final long DENIED_WINDOW_MS = 5_000, LOCKED_WINDOW_MS = 60_000;
    private static final int MAX_GUARD_KEYS = 10_000;
    private final AccountEvents events;
    private final AuditKey names;
    private final ObjectProvider<RequestMappingHandlerMapping> mappings;
    private final LongSupplier clock;
    private final Map<String, Long> recent = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public SecurityAudit(AccountEvents events, AuditKey names, @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping") ObjectProvider<RequestMappingHandlerMapping> mappings) {
        this(events, names, mappings, System::currentTimeMillis);
    }
    SecurityAudit(AccountEvents events, AuditKey names, ObjectProvider<RequestMappingHandlerMapping> mappings, LongSupplier clock) {
        this.events = events; this.names = names; this.mappings = mappings; this.clock = clock;
    }

    /** The one-way key stored instead of a typed login name (HMAC with the server's audit key). */
    public String nameKey(String username) { return names.nameKey(username); }

    /** Wrong password, unknown name and disabled account all look the same here, exactly as they do to the caller. */
    public void loginFailed(String typedName) {
        String key = names.nameKey(typedName);
        write(key, key, "LOGIN_FAILED", "reason=BAD_CREDENTIALS", 0);
    }

    /** {@code scope} is ACCOUNT (this name hit its limit) or ADDRESS (the caller's address did); the address itself is never stored. */
    public void loginLocked(String typedName, String scope) {
        String key = names.nameKey(typedName);
        write(key, key, "LOGIN_LOCKED", "scope=" + scope, LOCKED_WINDOW_MS);
    }

    /** The signed-in user typed a wrong current password (password change, portable link, deactivation). */
    public void passwordConfirmFailed(String username) { write(username, username, "PASSWORD_CONFIRM_FAILED", null, 0); }

    public void portableLoginFailed() { write("-", "-", "PORTABLE_LOGIN_FAILED", "reason=LINK_INVALID", LOCKED_WINDOW_MS); }

    public void inviteRejected(String typedName, String reason) {
        String key = names.nameKey(typedName);
        write(key, key, "INVITE_REJECTED", "reason=" + reason, 0);
    }

    public void inviteCreated(String actor, String inviteId, int maxUses, int expiresInDays) {
        write(actor, actor, "INVITE_CREATED", "inviteId=" + inviteId + ",maxUses=" + maxUses + ",expiresInDays=" + expiresInDays, 0);
    }
    public void inviteRevoked(String actor, String inviteId) { write(actor, actor, "INVITE_REVOKED", "inviteId=" + inviteId, 0); }
    public void inviteUsed(String newUsername, String inviteId) { write(newUsername, newUsername, "INVITE_USED", "inviteId=" + inviteId, 0); }

    /** 403 for a signed-in user: route template and role only, never the query string or body. */
    public void accessDenied(HttpServletRequest request, Authentication auth, String reason) {
        record(request, auth, "ACCESS_DENIED", reason);
    }
    public void csrfRejected(HttpServletRequest request, Authentication auth) { record(request, auth, "CSRF_REJECTED", "reason=CSRF_TOKEN"); }

    /** The management API refused a signed request; {@code code} is the problem code, nothing of the key or signature. */
    public void managementRejected(String code, String method) {
        write("-", "-", "MANAGE_AUTH_REJECTED", "code=" + code + ",method=" + method, DENIED_WINDOW_MS);
    }

    private void record(HttpServletRequest request, Authentication auth, String action, String reason) {
        boolean signedIn = auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken);
        String subject = signedIn ? auth.getName() : "-";
        String role = signedIn ? auth.getAuthorities().stream().map(a -> a.getAuthority()).filter(a -> a.startsWith("ROLE_")).map(a -> a.substring(5)).sorted().collect(Collectors.joining("+")) : "ANONYMOUS";
        String detail = "method=" + request.getMethod() + ",path=" + template(request) + ",role=" + role + (reason == null ? "" : "," + reason);
        write(subject, subject, action, detail, DENIED_WINDOW_MS);
    }

    private void write(String subject, String actor, String action, String detail, long guardWindowMs) {
        try {
            if (guardWindowMs > 0 && !admit(subject + "|" + action + "|" + detail, guardWindowMs)) return;
            events.record(subject, actor, action, detail);
        } catch (RuntimeException e) {
            log.warn("security event not recorded action={} cause={}", action, e.getClass().getSimpleName());
        }
    }

    private boolean admit(String key, long windowMs) {
        long now = clock.getAsLong();
        if (recent.size() > MAX_GUARD_KEYS) recent.values().removeIf(at -> now - at > LOCKED_WINDOW_MS);
        if (recent.size() > MAX_GUARD_KEYS) return false;
        Long previous = recent.get(key);
        if (previous != null && now - previous < windowMs) return false;
        recent.put(key, now);
        return true;
    }

    /** The MVC route pattern (e.g. /api/admin/users/{username}/status). Names, ids and anything the caller typed never reach the log. */
    String template(HttpServletRequest request) {
        try {
            if (request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String best) return best;
            String uri = request.getRequestURI();
            String path = uri.substring(Math.min(uri.length(), request.getContextPath().length()));
            var mapping = mappings.getIfAvailable();
            if (mapping != null) {
                var container = PathContainer.parsePath(path);
                PathPattern found = null;
                for (var info : mapping.getHandlerMethods().keySet()) {
                    var condition = info.getPathPatternsCondition();
                    if (condition == null) continue;
                    for (PathPattern pattern : condition.getPatterns())
                        if (pattern.matches(container) && (found == null || PathPattern.SPECIFICITY_COMPARATOR.compare(pattern, found) < 0)) found = pattern;
                }
                if (found != null) return found.getPatternString();
            }
            var literal = new StringBuilder();
            int kept = 0;
            for (String segment : path.split("/")) {
                if (segment.isEmpty()) continue;
                if (kept == 2 || !segment.matches("[a-z][a-z0-9-]{0,30}")) break;
                literal.append('/').append(segment); kept++;
            }
            return literal + "/**";
        } catch (RuntimeException e) { return "(unknown)"; }
    }
}
