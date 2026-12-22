package com.smartcloset.security;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.smartcloset.analytics.AnalyticsSettings;
import com.smartcloset.garment.ClosetPreferences;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    public record Credentials(String username, String password) {}
    /** {@code email} and {@code emailCode} are read only while mail is on (design 2026-11-24); otherwise ignored as before. */
    public record Registration(String username, String password, String displayName, String inviteCode, String email, String emailCode) {}
    public record PortableLoginRequest(String token) {}
    public record PortableLinkRequest(String currentPassword) {}
    public record PasswordChange(String currentPassword, String newPassword, Boolean signOutOthers) {}
    public record AnalyticsView(boolean optOut) {}
    /** {@code emailBound} / {@code emailMasked} appear only on /me while mail is on; null fields are left out, so nothing changes with mail off. */
    public record UserView(String username, String role, boolean mustChangePassword, boolean portableLogin, String displayName, String avatar,
                           @JsonInclude(JsonInclude.Include.NON_NULL) AnalyticsView analytics,
                           @JsonInclude(JsonInclude.Include.NON_NULL) Boolean emailBound,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String emailMasked) {
        UserView(ClosetAccountService.Profile p, boolean portableLogin) { this(p, portableLogin, null, null, null); }
        UserView(ClosetAccountService.Profile p, boolean portableLogin, AnalyticsView analytics, Boolean emailBound, String emailMasked) {
            this(p.username(), p.role(), p.mustChangePassword(), portableLogin, p.displayName(), p.avatar(), analytics, emailBound, emailMasked);
        }
    }
    private final AuthenticationManager authentication;
    private final SecurityContextRepository contexts;
    private final ClosetAccountService accounts;
    private final PortableLoginService portableLinks;
    private final LoginThrottle throttle;
    private final RegistrationService registrations;
    private final AccountEvents events;
    private final ClosetSessionRevoker sessions;
    private final SecurityAudit audit;
    private final ClosetLoginSessions loginSessions;
    private final AnalyticsSettings analytics;
    private final ClosetPreferences preferences;
    private final EmailAccounts emails;
    public AuthController(AuthenticationManager authentication, SecurityContextRepository contexts, ClosetAccountService accounts, PortableLoginService portableLinks,
            LoginThrottle throttle, RegistrationService registrations, AccountEvents events, ClosetSessionRevoker sessions, SecurityAudit audit,
            ClosetLoginSessions loginSessions, AnalyticsSettings analytics, ClosetPreferences preferences, EmailAccounts emails) {
        this.authentication = authentication; this.contexts = contexts; this.accounts = accounts; this.portableLinks = portableLinks;
        this.throttle = throttle; this.registrations = registrations; this.events = events; this.sessions = sessions; this.audit = audit;
        this.loginSessions = loginSessions;
        this.analytics = analytics;
        this.preferences = preferences;
        this.emails = emails;
    }

    @GetMapping("/csrf") public Map<String, String> csrf(CsrfToken token) { return Map.of("token", token.getToken()); }

    /** Every authentication failure (unknown, wrong password, disabled, locked) answers the same 401 so accounts cannot be probed. */
    @PostMapping("/login") public ResponseEntity<?> login(@RequestBody Credentials typed, HttpServletRequest request, HttpServletResponse response) {
        return login(typed, false, request, response);
    }

    /** Undoes a closing that is still waiting and signs in; needs the password again. Otherwise the same as /login. */
    @PostMapping("/reactivate") public ResponseEntity<?> reactivate(@RequestBody Credentials typed, HttpServletRequest request, HttpServletResponse response) {
        return login(typed, true, request, response);
    }

    private ResponseEntity<?> login(Credentials typed, boolean reopen, HttpServletRequest request, HttpServletResponse response) {
        // Design 2026-11-24 §4.4: with mail on, a bound address is turned into its username first, so both spellings share one throttle count.
        String loginName = emails.resolveLogin(typed.username());
        var credentials = loginName == typed.username() ? typed : new Credentials(loginName, typed.password());
        String address = request.getRemoteAddr();
        long wait = throttle.reserveLogin(credentials.username(), address);
        if (wait > 0) {
            audit.loginLocked(credentials.username(), throttle.lockScope(credentials.username(), address));
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", Long.toString(wait))
                .body(Map.of("code", "LOGIN_THROTTLED", "message", "登录失败次数过多，请 " + Math.max(1, (wait + 59) / 60) + " 分钟后再试。"));
        }
        try {
            var auth = authentication.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(credentials.username(), credentials.password()));
            throttle.loginSucceeded(auth.getName(), address);
            return ResponseEntity.ok(signIn(auth, request, response));
        } catch (AccountClosingException e) {
            throttle.loginSucceeded(e.username(), address);
            if (!reopen) return ResponseEntity.status(HttpStatus.CONFLICT).header("Cache-Control", "no-store")
                    .body(Map.of("code", "ACCOUNT_CLOSING", "message", "这个账号正在注销。", "purgeAtMs", e.purgeAtMs()));
            if (!accounts.reopen(e.username())) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "BAD_CREDENTIALS", "message", "账号或密码不正确。"));
            events.record(e.username(), e.username(), "REACTIVATED", null);
            var account = accounts.find(e.username());
            return ResponseEntity.ok(signIn(UsernamePasswordAuthenticationToken.authenticated(account.username(), null,
                    List.of(new SimpleGrantedAuthority("ROLE_" + account.role()))), request, response));
        } catch (AuthenticationException e) {
            audit.loginFailed(credentials.username());
            // The failure just booked may have been the one that reaches the limit: show the lock at the moment it engages.
            if (throttle.loginRetryAfter(credentials.username(), address) > 0) audit.loginLocked(credentials.username(), throttle.lockScope(credentials.username(), address));
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "BAD_CREDENTIALS", "message", "账号或密码不正确。"));
        }
    }

    @GetMapping("/registration") public Map<String, Object> registration() {
        if (!emails.available()) return Map.of("mode", registrations.mode().name());
        var view = new java.util.LinkedHashMap<String, Object>();
        view.put("mode", registrations.mode().name()); view.put("emailRequired", emails.emailRequired());
        return view;
    }

    /** Self registration signs the new account in exactly like a password login. */
    @PostMapping("/register") public ResponseEntity<?> register(@RequestBody Registration body, HttpServletRequest request, HttpServletResponse response) {
        if (registrations.mode() == AccountProperties.Registration.CLOSED)
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", "REGISTRATION_CLOSED", "message", "当前未开放注册，请联系管理员开通账号。"));
        long wait = throttle.tryRegister(request.getRemoteAddr());
        if (wait > 0) return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", Long.toString(wait))
                .body(Map.of("code", "REGISTRATION_THROTTLED", "message", "注册过于频繁，请稍后再试。"));
        RegistrationService.EmailStep emailStep = null;
        if (emails.available()) {
            boolean given = body.email() != null && !body.email().isBlank();
            if (emails.emailRequired() && (!given || body.emailCode() == null || body.emailCode().isBlank()))
                return ResponseEntity.badRequest().body(Map.of("code", "EMAIL_REQUIRED", "message", "请填写邮箱和验证码。"));
            if (given) emailStep = emails.registrationStep(body.email(), body.emailCode());
        }
        RegistrationService.Registered registered;
        try {
            registered = emailStep == null ? registrations.register(body.username(), body.password(), body.displayName(), body.inviteCode())
                    : registrations.register(body.username(), body.password(), body.displayName(), body.inviteCode(), emailStep);
        }
        catch (com.smartcloset.image.ProcessingException e) {
            if ("INVITE_INVALID".equals(e.code())) audit.inviteRejected(body.username(), e.code());
            // Site-wide daily cap (issue #129): tell the client to come back after midnight (Asia/Shanghai).
            if (RegistrationService.DAILY_LIMIT_CODE.equals(e.code())) {
                long untilMidnight = (QuotaPolicy.today().plusDays(1).atStartOfDay(QuotaPolicy.ZONE).toInstant().toEpochMilli() - System.currentTimeMillis() + 999) / 1000;
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", Long.toString(Math.max(1, untilMidnight)))
                        .body(Map.of("code", e.code(), "message", e.getMessage()));
            }
            throw e;
        }
        events.record(registered.username(), registered.username(), "REGISTERED", "via=" + registered.registeredVia());
        if (emailStep != null) events.record(registered.username(), registered.username(), "EMAIL_BOUND", null);
        if (registered.inviteId() != null) audit.inviteUsed(registered.username(), registered.inviteId());
        var account = accounts.find(registered.username());
        var auth = UsernamePasswordAuthenticationToken.authenticated(account.username(), null, List.of(new SimpleGrantedAuthority("ROLE_" + account.role())));
        return ResponseEntity.ok(signIn(auth, request, response));
    }

    private UserView signIn(Authentication auth, HttpServletRequest request, HttpServletResponse response) {
        var context = SecurityContextHolder.createEmptyContext(); context.setAuthentication(auth); SecurityContextHolder.setContext(context);
        if (request.getSession(false) != null) request.getSession(false).invalidate();
        contexts.saveContext(context, request, response);
        request.getSession().setAttribute(ClosetSessionRevoker.DEVICE_ATTRIBUTE, ClosetSessionRevoker.device(request.getHeader("User-Agent")));
        loginSessions.onLogin(auth, request, response);
        accounts.recordLogin(auth.getName());
        events.record(auth.getName(), auth.getName(), "LOGIN_SUCCEEDED", null);
        return new UserView(accounts.profile(auth.getName()), false);
    }

    @PostMapping("/portable-login") public ResponseEntity<?> portableLogin(@RequestBody PortableLoginRequest request, HttpServletRequest servletRequest, HttpServletResponse response) {
        var grant = portableLinks.consume(request.token());
        if (grant == null) audit.portableLoginFailed();
        if (grant == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).header("Cache-Control", "no-store").body(Map.of("message", "便携登录链接无效、已使用或已过期，请让分享者重新生成。"));
        String owner = grant.owner();
        var account = accounts.find(owner);
        var auth = UsernamePasswordAuthenticationToken.authenticated(owner, null, List.of(new SimpleGrantedAuthority("ROLE_" + account.role())));
        var context = SecurityContextHolder.createEmptyContext(); context.setAuthentication(auth); SecurityContextHolder.setContext(context);
        if (servletRequest.getSession(false) != null) servletRequest.getSession(false).invalidate();
        servletRequest.getSession(true).setMaxInactiveInterval(24 * 60 * 60);
        servletRequest.getSession().setAttribute(PortableLoginService.SESSION_LINK, grant.id());
        servletRequest.getSession().setAttribute(ClosetSessionRevoker.DEVICE_ATTRIBUTE, ClosetSessionRevoker.device(servletRequest.getHeader("User-Agent")));
        contexts.saveContext(context, servletRequest, response);
        loginSessions.onLogin(auth, servletRequest, response);
        events.record(owner, owner, "LOGIN_SUCCEEDED", "via=portable-link");
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(new UserView(accounts.profile(owner), true));
    }

    @GetMapping("/portable-links") public ResponseEntity<List<PortableLoginService.Link>> portableLinks() {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(portableLinks.list(ClosetIdentity.username()));
    }

    @PostMapping("/portable-links") public ResponseEntity<?> createPortableLink(@RequestBody PortableLinkRequest request, HttpServletRequest servletRequest) {
        var rejected = verifyCurrentPassword(request.currentPassword(), servletRequest);
        if (rejected != null) return rejected;
        try { return ResponseEntity.ok().header("Cache-Control", "no-store").body(portableLinks.create(ClosetIdentity.username(), request.currentPassword())); }
        catch (IllegalArgumentException | IllegalStateException e) { return ResponseEntity.badRequest().header("Cache-Control", "no-store").body(Map.of("message", e.getMessage())); }
    }

    @DeleteMapping("/portable-links/{id}") public ResponseEntity<Void> revokePortableLink(@PathVariable String id) {
        return portableLinks.revoke(ClosetIdentity.username(), id) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    @GetMapping("/me") public UserView me(HttpServletRequest request) {
        String name = ClosetIdentity.username(); var user = accounts.profile(name);
        if (user == null) throw new org.springframework.web.server.ResponseStatusException(HttpStatus.UNAUTHORIZED);
        AnalyticsView analyticsView = analytics.available() ? new AnalyticsView("ADMIN".equals(user.role()) || preferences.analyticsOptOut(name)) : null;
        var email = emails.available() ? emails.view(name) : null;
        return new UserView(user,
                request.getSession(false) != null && request.getSession(false).getAttribute(PortableLoginService.SESSION_LINK) != null, analyticsView,
                email == null ? null : email.emailBound(), email == null ? null : email.emailMasked());
    }


    @PostMapping("/password") public ResponseEntity<?> password(@RequestBody PasswordChange request, HttpServletRequest servletRequest,
            HttpServletResponse response) {
        // A must-change session was opened with the initial password just now; changePassword skips the current one too.
        if (!accounts.mustChange(ClosetIdentity.username())) {
            var rejected = verifyCurrentPassword(request.currentPassword(), servletRequest);
            if (rejected != null) return rejected;
        }
        try {
            String name = ClosetIdentity.username(); accounts.changePassword(name, request.currentPassword(), request.newPassword());
            int revoked = Boolean.FALSE.equals(request.signOutOthers()) ? 0
                    : sessions.revokeOthers(name, servletRequest.getSession(false) == null ? null : servletRequest.getSession(false).getId());
            events.record(name, name, "PASSWORD_CHANGED", "revokedSessions=" + revoked);
            if (emails.available()) emails.notify(emails.email(name), "修改了密码");
            return ResponseEntity.noContent().build();
        } catch (IllegalArgumentException e) { return ResponseEntity.badRequest().body(Map.of("message", e.getMessage())); }
    }

    private ResponseEntity<?> verifyCurrentPassword(String password, HttpServletRequest request) {
        String name = ClosetIdentity.username();
        long wait = throttle.reserveLogin(name, request.getRemoteAddr());
        if (wait > 0) return ResponseEntity.status(429).header("Retry-After", Long.toString(wait)).body(Map.of("message", "密码验证次数过多，请稍后再试。"));
        if (!accounts.matches(name, password)) {
            audit.passwordConfirmFailed(name);
            return ResponseEntity.badRequest().body(Map.of("message", "当前密码不正确。"));
        }
        throttle.loginSucceeded(name, request.getRemoteAddr());
        return null;
    }

    @PostMapping("/logout") public ResponseEntity<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        new SecurityContextLogoutHandler().logout(request, response, SecurityContextHolder.getContext().getAuthentication());
        return ResponseEntity.noContent().build();
    }
}
