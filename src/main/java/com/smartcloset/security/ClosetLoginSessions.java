package com.smartcloset.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.security.Principal;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.session.SessionInformation;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.authentication.session.ConcurrentSessionControlAuthenticationStrategy;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.session.security.SpringSessionBackedSessionRegistry;
import org.springframework.stereotype.Component;

/**
 * Issue #153: at most {@link #MAX} signed-in sessions per account across password, registration and portable logins.
 * The login controllers authenticate by hand, so the framework's SessionManagementFilter never runs the strategy; they
 * call {@link #onLogin} instead. The registry reads the persisted Spring Sessions by principal name (the same index
 * revocation uses), so counts survive restarts and logout, revocation and expiry free a slot at once. When a login
 * exceeds the limit the least recently used sessions are signed out.
 * <p>
 * Issue #175: a signed-out session is not deleted but emptied into a tombstone: every attribute (security context,
 * device summary, portable link) is removed, so it no longer authenticates and drops out of the account's index
 * (PRINCIPAL_NAME becomes null), and only {@link #EVICTED_ATTRIBUTE} is left. The next request from that device then
 * answers 401 SESSION_EVICTED instead of the generic 401, without revealing anything about the other devices. The
 * tombstone keeps the original last access time and inactivity timeout, so Spring Session's expiry cleanup removes it
 * exactly when the session would have expired anyway (the absolute lifetime still applies); signing in again on that
 * device replaces it with a fresh session.
 */
@Component
public class ClosetLoginSessions {
    public static final int MAX = 5;
    public static final String EVICTED_ATTRIBUTE = "closet.evicted";
    private final ConcurrentSessionControlAuthenticationStrategy strategy;

    public ClosetLoginSessions(FindByIndexNameSessionRepository<? extends Session> sessions) {
        strategy = strategy(sessions);
        strategy.setMaximumSessions(MAX);
        strategy.setExceptionIfMaximumExceeded(false);
    }

    /** Call after the new session exists; the current session is never the one removed. */
    public void onLogin(Authentication authentication, HttpServletRequest request, HttpServletResponse response) {
        strategy.onAuthentication(authentication, request, response);
    }

    private static <S extends Session> ConcurrentSessionControlAuthenticationStrategy strategy(FindByIndexNameSessionRepository<S> sessions) {
        SessionRegistry registry = new SpringSessionBackedSessionRegistry<>(sessions) {
            /** Only sessions that still authenticate: not past their inactivity timeout and not marked expired. */
            @Override public List<SessionInformation> getAllSessions(Object principal, boolean includeExpiredSessions) {
                return sessions.findByPrincipalName(name(principal)).values().stream().filter(s -> includeExpiredSessions || !s.isExpired())
                        .map(s -> new SessionInformation(principal, s.getId(), Date.from(s.getLastAccessedTime()))).toList();
            }
        };
        return new ConcurrentSessionControlAuthenticationStrategy(registry) {
            @Override protected void allowableSessionsExceeded(List<SessionInformation> live, int allowed, SessionRegistry ignored) {
                var oldest = live.stream().sorted(Comparator.comparing(SessionInformation::getLastRequest)).toList();
                for (var session : oldest.subList(0, Math.max(0, live.size() - allowed + 1))) evict(sessions, session.getSessionId());
            }
        };
    }

    private static <S extends Session> void evict(FindByIndexNameSessionRepository<S> sessions, String id) {
        S session = sessions.findById(id);
        if (session == null) return;
        for (String attribute : List.copyOf(session.getAttributeNames())) session.removeAttribute(attribute);
        session.setAttribute(EVICTED_ATTRIBUTE, Boolean.TRUE);
        sessions.save(session);
    }

    /** True when the request still carries a session that a newer login on the same account signed out. */
    public static boolean evicted(HttpServletRequest request) {
        var session = request.getSession(false);
        try { return session != null && Boolean.TRUE.equals(session.getAttribute(EVICTED_ATTRIBUTE)); }
        catch (IllegalStateException invalidated) { return false; }
    }

    static String name(Object principal) {
        if (principal instanceof UserDetails user) return user.getUsername();
        if (principal instanceof Principal p) return p.getName();
        return String.valueOf(principal);
    }
}
