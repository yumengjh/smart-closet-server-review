package com.smartcloset.security;

import com.smartcloset.image.ProcessingException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** The signed-in user's own profile, devices and deactivation. Portable sessions may only edit the profile (PortableLoginFilter). */
@RestController
@RequestMapping("/api/auth")
public class AccountController {
    public record ProfileView(String username, String displayName, String role, long createdAtMs, Long lastLoginAtMs, String registeredVia, String avatar) {}
    public record Deactivation(String currentPassword) {}
    private final ClosetAccountService accounts;
    private final ClosetSessionRevoker sessions;
    private final AccountEvents events;
    private final LoginThrottle throttle;
    private final EmailAccounts emails;
    private final com.smartcloset.closing.AccountPurge purge;
    public AccountController(ClosetAccountService accounts, ClosetSessionRevoker sessions, AccountEvents events, LoginThrottle throttle,
            EmailAccounts emails, com.smartcloset.closing.AccountPurge purge) {
        this.emails = emails; this.purge = purge;
        this.accounts = accounts; this.sessions = sessions; this.events = events; this.throttle = throttle;
    }

    @GetMapping("/profile") public ProfileView profile() { return view(ClosetIdentity.username()); }

    /** Changes only the fields that are present: {@code displayName} (null or blank clears it) and {@code avatar}. */
    @Transactional
    @PatchMapping("/profile") public ProfileView updateProfile(@RequestBody Map<String, Object> body) {
        String name = ClosetIdentity.username();
        if (accounts.mustChange(name)) throw new ProcessingException(HttpStatus.FORBIDDEN, "PASSWORD_CHANGE_REQUIRED", "请先修改初始密码，再使用衣柜功能。");
        boolean named = body.containsKey("displayName"), pictured = body.containsKey("avatar");
        if (!named && !pictured) throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "没有要修改的内容。");
        try {
            if (named) accounts.updateDisplayName(name, text(body.get("displayName")));
            if (pictured) accounts.updateAvatar(name, text(body.get("avatar")));
        }
        catch (IllegalArgumentException e) { throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage()); }
        if (named) events.record(name, name, "PROFILE_UPDATED", null);
        return view(name);
    }

    @GetMapping("/sessions") public ResponseEntity<List<ClosetSessionRevoker.OwnSession>> sessions(HttpServletRequest request) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(sessions.list(ClosetIdentity.username(), currentSession(request)));
    }

    /** Other devices lose their session and every portable grant of the account. */
    @DeleteMapping("/sessions/others") public Map<String, Integer> signOutOthers(HttpServletRequest request) {
        String name = ClosetIdentity.username();
        int revoked = sessions.revokeOthers(name, currentSession(request));
        accounts.revokePortableLinks(name);
        events.record(name, name, "SESSIONS_REVOKED", "revokedSessions=" + revoked);
        return Map.of("revokedSessions", revoked);
    }

    /** Signs one other device out; the current one uses /logout. */
    @DeleteMapping("/sessions/{sessionRef}") public ResponseEntity<Void> signOutOne(@PathVariable String sessionRef, HttpServletRequest request) {
        String name = ClosetIdentity.username();
        String current = currentSession(request);
        if (current != null && ClosetSessionRevoker.reference(current).equals(sessionRef))
            throw new ProcessingException(HttpStatus.CONFLICT, "CURRENT_SESSION", "这是当前设备，请直接退出登录。");
        if (!sessions.revokeOne(name, sessionRef))
            throw new ProcessingException(HttpStatus.NOT_FOUND, "SESSION_NOT_FOUND", "这台设备已经退出了。");
        events.record(name, name, "SESSIONS_REVOKED", "revokedSessions=1");
        return ResponseEntity.noContent().build();
    }

    /** What closing deletes, and when; shown before the user confirms. */
    @GetMapping("/closing-preview") public com.smartcloset.closing.AccountPurge.Preview closingPreview() { return purge.preview(ClosetIdentity.username()); }

    @PostMapping("/deactivate") public ResponseEntity<Map<String, Object>> deactivate(@RequestBody Deactivation body, HttpServletRequest request, HttpServletResponse response) {
        String name = ClosetIdentity.username();
        long wait = throttle.reserveLogin(name, request.getRemoteAddr());
        if (wait > 0) throw new ProcessingException(HttpStatus.TOO_MANY_REQUESTS, "LOGIN_THROTTLED", "密码验证次数过多，请稍后再试。");
        if (accounts.mustChange(name) || !accounts.matches(name, body.currentPassword()))
            throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_PASSWORD", "当前密码不正确。");
        throttle.loginSucceeded(name, request.getRemoteAddr());
        try { accounts.deactivate(name); }
        catch (ClosetAccountService.LastAdminException e) { throw new ProcessingException(HttpStatus.CONFLICT, "LAST_ADMIN_PROTECTED", "你是最后一个启用的管理员，不能注销账号。"); }
        catch (ClosetAccountService.ShowcaseAccountException e) { throw new ProcessingException(HttpStatus.CONFLICT, "SHOWCASE_ACCOUNT", e.getMessage()); }
        long purgeAt = accounts.profile(name).purgeAtMs();
        events.record(name, name, "DEACTIVATED", null);
        String day = java.time.Instant.ofEpochMilli(purgeAt).atZone(QuotaPolicy.ZONE).toLocalDate().toString();
        emails.notify(emails.email(name), "申请了注销账号，全部数据会在 " + day + " 永久删除，在那之前用原密码登录可以取消");
        new SecurityContextLogoutHandler().logout(request, response, SecurityContextHolder.getContext().getAuthentication());
        return ResponseEntity.ok(Map.of("purgeAtMs", purgeAt));
    }

    private ProfileView view(String name) {
        var p = accounts.profile(name);
        if (p == null) throw new ProcessingException(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_REQUIRED", "登录已失效，请重新登录。");
        return new ProfileView(p.username(), p.displayName(), p.role(), p.createdAtMs(), p.lastLoginAtMs(), p.registeredVia(), p.avatar());
    }

    private static String text(Object value) {
        if (value == null || value instanceof String) return (String) value;
        throw new IllegalArgumentException("资料格式不正确。");
    }

    private static String currentSession(HttpServletRequest request) { return request.getSession(false) == null ? null : request.getSession(false).getId(); }
}
