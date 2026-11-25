package com.smartcloset.security;

import com.smartcloset.feedback.FeedbackChallenges;
import com.smartcloset.image.ProcessingException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Email code, binding and password reset routes (design 2026-11-24 §4.4). The challenge, code request and reset are open to signed-out
 * visitors (SecurityConfiguration) but still need the CSRF token; binding needs a password session (PortableLoginFilter refuses
 * portable sessions). With mail off every route answers 404 EMAIL_DISABLED. Nothing here logs an address or a code.
 */
@RestController
@RequestMapping("/api/auth")
public class EmailAccountController {
    public record CodeRequest(String purpose, String email, String login, String challenge, String nonce) {}
    public record BindCodeRequest(String email, String currentPassword) {}
    public record BindRequest(String email, String code) {}
    public record UnbindRequest(String currentPassword) {}
    public record PasswordReset(String login, String code, String newPassword) {}

    private final EmailAccounts emails;
    private final ClosetAccountService accounts;
    private final RegistrationService registrations;
    private final LoginThrottle throttle;
    private final SecurityAudit audit;
    private final AccountEvents events;

    public EmailAccountController(EmailAccounts emails, ClosetAccountService accounts, RegistrationService registrations, LoginThrottle throttle,
                                  SecurityAudit audit, AccountEvents events) {
        this.emails = emails; this.accounts = accounts; this.registrations = registrations; this.throttle = throttle; this.audit = audit; this.events = events;
    }

    @GetMapping("/email-code/challenge")
    public ResponseEntity<FeedbackChallenges.Challenge> challenge() {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(emails.challenge());
    }

    /** 202 {"cooldownSeconds":60} whether or not the address or account exists. */
    @PostMapping("/email-code")
    public ResponseEntity<EmailAccounts.Cooldown> requestCode(@RequestBody CodeRequest body, HttpServletRequest request) {
        if (body == null) throw new ProcessingException(HttpStatus.BAD_REQUEST, "EMAIL_PURPOSE_INVALID", "purpose 只能是 REGISTER 或 RESET。");
        var cooldown = emails.requestCode(body.purpose(), body.email(), body.login(), body.challenge(), body.nonce(), request.getRemoteAddr(),
                registrations.mode() != AccountProperties.Registration.CLOSED);
        return ResponseEntity.status(HttpStatus.ACCEPTED).header("Cache-Control", "no-store").body(cooldown);
    }

    /** New password by email code: signs the account out everywhere and revokes portable links; no automatic sign-in. */
    @PostMapping("/password-reset")
    public ResponseEntity<Void> resetPassword(@RequestBody PasswordReset body) {
        if (!emails.available()) throw new ProcessingException(HttpStatus.NOT_FOUND, "EMAIL_DISABLED", "邮件功能未开启。");
        if (body == null) throw EmailAccounts.codeInvalid();
        try { ClosetAccountService.checkPassword(body.newPassword()); }
        catch (IllegalArgumentException e) { throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage()); }
        int[] revoked = {0};
        var account = emails.transactions().execute(status -> {
            var found = emails.consumeReset(body.login(), body.code());
            revoked[0] = accounts.resetPasswordByEmail(found.username(), body.newPassword());
            return found;
        });
        throttle.clearUser(account.username());
        events.record(account.username(), account.username(), "PASSWORD_RESET_EMAIL", "revokedSessions=" + revoked[0]);
        emails.notify(account.email(), "通过邮箱找回了密码");
        return ResponseEntity.noContent().build();
    }

    /** 202 {"cooldownSeconds":60}; the current password is checked like a password change. */
    @PostMapping("/email/code")
    public ResponseEntity<?> requestBindCode(@RequestBody BindCodeRequest body, HttpServletRequest request) {
        String name = settled();
        var rejected = verifyCurrentPassword(body == null ? null : body.currentPassword(), request);
        if (rejected != null) return rejected;
        var cooldown = emails.requestBindCode(name, body.email(), request.getRemoteAddr());
        return ResponseEntity.status(HttpStatus.ACCEPTED).header("Cache-Control", "no-store").body(cooldown);
    }

    /** Binds or replaces the address; the previous address gets a security notice. */
    @PutMapping("/email")
    public EmailAccounts.EmailView bind(@RequestBody BindRequest body) {
        String name = settled();
        if (body == null) throw EmailAccounts.codeInvalid();
        String previous = emails.bind(name, body.email(), body.code());
        var view = emails.view(name);
        boolean changed = previous != null && !previous.equals(emails.email(name));
        events.record(name, name, changed ? "EMAIL_CHANGED" : "EMAIL_BOUND", null);
        if (changed) emails.notify(previous, "更换了绑定邮箱");
        return view;
    }

    /** Removes the address; afterwards the password can no longer be reset by email. */
    @DeleteMapping("/email")
    public ResponseEntity<?> unbind(@RequestBody(required = false) UnbindRequest body, HttpServletRequest request) {
        String name = settled();
        var rejected = verifyCurrentPassword(body == null ? null : body.currentPassword(), request);
        if (rejected != null) return rejected;
        String previous = emails.unbind(name);
        if (previous != null) {
            events.record(name, name, "EMAIL_REMOVED", null);
            emails.notify(previous, "解绑了邮箱");
        }
        return ResponseEntity.ok(emails.view(name));
    }

    @ExceptionHandler(EmailAccounts.Throttled.class)
    public ResponseEntity<Map<String, Object>> throttled(EmailAccounts.Throttled e) {
        var body = new LinkedHashMap<String, Object>();
        body.put("code", e.code()); body.put("message", e.getMessage()); body.put("retryAfterSeconds", e.retryAfterSeconds());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", Long.toString(e.retryAfterSeconds())).body(body);
    }

    /** Mail on, signed in with a settled password. */
    private String settled() {
        if (!emails.available()) throw new ProcessingException(HttpStatus.NOT_FOUND, "EMAIL_DISABLED", "邮件功能未开启。");
        String name = ClosetIdentity.username();
        if (accounts.mustChange(name)) throw new ProcessingException(HttpStatus.FORBIDDEN, "PASSWORD_CHANGE_REQUIRED", "请先修改初始密码，再使用衣柜功能。");
        return name;
    }

    /** Same wording, throttle and audit as the password change in {@link AuthController}, plus an error code. */
    private ResponseEntity<?> verifyCurrentPassword(String password, HttpServletRequest request) {
        String name = ClosetIdentity.username();
        long wait = throttle.reserveLogin(name, request.getRemoteAddr());
        if (wait > 0) return ResponseEntity.status(429).header("Retry-After", Long.toString(wait))
                .body(Map.of("code", "LOGIN_THROTTLED", "message", "密码验证次数过多，请稍后再试。"));
        if (password == null || !accounts.matches(name, password)) {
            audit.passwordConfirmFailed(name);
            return ResponseEntity.badRequest().body(Map.of("code", "INVALID_PASSWORD", "message", "当前密码不正确。"));
        }
        throttle.loginSucceeded(name, request.getRemoteAddr());
        return null;
    }
}
