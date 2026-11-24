package com.smartcloset.security;

import com.smartcloset.feedback.FeedbackChallenges;
import com.smartcloset.image.ProcessingException;
import com.smartcloset.mail.MailPurpose;
import com.smartcloset.mail.MailService;
import com.smartcloset.mail.MailTemplate;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Email accounts (design 2026-11-24 §4): verified addresses on {@code closet_user}, 6-digit codes for registration, binding and
 * password reset, and the limits around them. Only verified addresses are stored on the account; codes and addresses elsewhere are
 * HMAC digests ({@link AuditKey}). Answers never tell whether an address or account exists: a registration code request for a taken
 * address mails a "you already have an account" notice instead, a reset request for an unknown or unbound account mails nothing,
 * and both answer the same 202. Every feature here exists only while {@link MailService#available()}.
 */
@Service
public class EmailAccounts {
    public record Cooldown(int cooldownSeconds) {}
    public record EmailView(boolean emailBound, String emailMasked) {}
    public record Account(String username, String email) {}

    public static final String REGISTER = "REGISTER", BIND = "BIND", RESET = "RESET";
    static final int CODE_TTL_MINUTES = 10, MAX_ATTEMPTS = 5, COOLDOWN_SECONDS = 60;
    static final String CODE_INVALID = "EMAIL_CODE_INVALID", THROTTLED = "EMAIL_CODE_THROTTLED";
    private static final long MINUTE = 60_000L, HOUR = 60 * MINUTE, DAY = 24 * HOUR;
    private static final Logger log = LoggerFactory.getLogger(EmailAccounts.class);

    private record Limit(String bucket, int max, long windowStartMs) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx, separate;
    private final MailService mail;
    private final AuditKey keys;
    private final FeedbackChallenges challenges;
    private final boolean emailRequired;
    private final LongSupplier clock;
    private final SecureRandom random = new SecureRandom();
    private final Object limitLock = new Object();
    private ScheduledExecutorService janitor;

    @Autowired
    public EmailAccounts(JdbcTemplate jdbc, PlatformTransactionManager transactions, MailService mail, AuditKey keys, FeedbackChallenges challenges,
                         @Value("${closet.account.email-required:true}") boolean emailRequired) {
        this(jdbc, transactions, mail, keys, challenges, emailRequired, System::currentTimeMillis);
    }
    EmailAccounts(JdbcTemplate jdbc, PlatformTransactionManager transactions, MailService mail, AuditKey keys, FeedbackChallenges challenges,
                  boolean emailRequired, LongSupplier clock) {
        this.jdbc = jdbc; this.mail = mail; this.keys = keys; this.challenges = challenges; this.emailRequired = emailRequired; this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
        this.separate = new TransactionTemplate(transactions);
        separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @PostConstruct void start() {
        janitor = Executors.newSingleThreadScheduledExecutor(r -> { var t = new Thread(r, "email-code-janitor"); t.setDaemon(true); return t; });
        janitor.scheduleWithFixedDelay(() -> {
            try { purge(clock.getAsLong()); } catch (RuntimeException e) { log.warn("email code purge failed: {}", e.getClass().getSimpleName()); }
        }, 5, 60, TimeUnit.MINUTES);
    }
    @PreDestroy void stop() { if (janitor != null) janitor.shutdownNow(); }

    /** Mail is on and configured. When false every email feature is hidden and old behaviour applies byte for byte. */
    public boolean available() { return mail.available(); }
    /** Self registration must carry a verified email. */
    public boolean emailRequired() { return available() && emailRequired; }

    // ---- reading -------------------------------------------------------------------------------------------------------------

    /** Login with a bound address: returns the account's username, otherwise {@code typed} unchanged (also when mail is off). */
    public String resolveLogin(String typed) {
        if (typed == null || !available() || typed.indexOf('@') < 0) return typed;
        String email = MailService.normalizeAddress(typed);
        if (email == null) return typed;
        var rows = jdbc.query("SELECT username FROM closet_user WHERE email=?", (r, n) -> r.getString(1), email);
        return rows.isEmpty() ? typed : rows.getFirst();
    }

    public String email(String username) {
        var rows = jdbc.query("SELECT email FROM closet_user WHERE username=?", (r, n) -> r.getString(1), username);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public EmailView view(String username) {
        String email = email(username);
        return new EmailView(email != null, MailService.mask(email));
    }

    // ---- code requests -------------------------------------------------------------------------------------------------------

    public FeedbackChallenges.Challenge challenge() {
        requireAvailable();
        return challenges.issue(FeedbackChallenges.EMAIL);
    }

    /**
     * Signed-out code request (REGISTER or RESET). Proof of work first, then the visible limits (typed address or login, network
     * address, site-wide day), all booked whether or not an account exists. The mailbox's own limit is checked silently.
     */
    public Cooldown requestCode(String purpose, String typedEmail, String login, String challenge, String nonce, String address, boolean registrationOpen) {
        requireAvailable();
        String kind = purpose == null ? "" : purpose.strip().toUpperCase(Locale.ROOT);
        if (!kind.equals(REGISTER) && !kind.equals(RESET)) throw bad("EMAIL_PURPOSE_INVALID", "purpose 只能是 REGISTER 或 RESET。");
        String email = null, typedLogin = null;
        if (kind.equals(REGISTER)) {
            if (!registrationOpen) throw new ProcessingException(HttpStatus.FORBIDDEN, "REGISTRATION_CLOSED", "当前未开放注册，请联系管理员开通账号。");
            email = requireEmail(typedEmail);
        } else {
            typedLogin = login == null ? "" : login.strip();
            if (typedLogin.isEmpty() || typedLogin.length() > 254) throw bad("LOGIN_REQUIRED", "请填写用户名或邮箱。");
        }
        challenges.consume(FeedbackChallenges.EMAIL, challenge, nonce);
        long now = clock.getAsLong();
        String subject = kind.equals(REGISTER) ? "reg:" + keys.throttleKey("email-code:" + email) : "reset:" + keys.throttleKey("reset-login:" + typedLogin.toLowerCase(Locale.ROOT));
        var limits = new ArrayList<>(typedLimits(subject, now));
        limits.add(addressLimit(address, now));
        limits.add(new Limit("anon:day", mail.properties().anonymousDailyLimit(), startOfToday(now)));
        book(limits, now);
        if (kind.equals(REGISTER)) {
            if (emailTaken(email)) deliver(email, MailPurpose.REGISTER_EXISTS, MailTemplate.REGISTER_EXISTS, Map.of(), now, true);
            else issueCode(REGISTER, email, null, address, MailPurpose.REGISTER_CODE, MailTemplate.REGISTER_CODE, now);
        } else {
            var account = resetAccount(typedLogin);
            if (account != null) issueCode(RESET, account.email(), account.username(), address, MailPurpose.RESET_CODE, MailTemplate.RESET_CODE, now);
        }
        return new Cooldown(COOLDOWN_SECONDS);
    }

    /** Signed-in binding code for a new address; the current password was already verified by the caller. */
    public Cooldown requestBindCode(String username, String typedEmail, String address) {
        requireAvailable();
        String email = requireEmail(typedEmail);
        if (email.equals(email(username))) throw bad("EMAIL_ALREADY_BOUND", "这个邮箱已经绑定在你的账号上了。");
        long now = clock.getAsLong();
        var limits = new ArrayList<>(typedLimits("bind:" + keys.throttleKey("email-code:" + email), now));
        limits.add(addressLimit(address, now));
        limits.add(new Limit("acct:" + keys.throttleKey("email-user:" + username.toLowerCase(Locale.ROOT)), 5, now - HOUR));
        book(limits, now);
        // Bound to someone else: the owner of the address hears about it, the requester learns nothing.
        if (emailTaken(email)) deliver(email, MailPurpose.REGISTER_EXISTS, MailTemplate.REGISTER_EXISTS, Map.of(), now, true);
        else issueCode(BIND, email, username, address, MailPurpose.BIND_CODE, MailTemplate.BIND_CODE, now);
        return new Cooldown(COOLDOWN_SECONDS);
    }

    // ---- using codes ---------------------------------------------------------------------------------------------------------

    /** The {@link RegistrationService.EmailStep} of a registration with {@code email} and {@code code}. */
    public RegistrationService.EmailStep registrationStep(String typedEmail, String code) {
        String email = MailService.normalizeAddress(typedEmail);
        if (email == null) throw bad("EMAIL_INVALID", "邮箱格式不正确。");
        return new RegistrationService.EmailStep() {
            @Override public void verify() {
                if (emailTaken(email)) throw codeInvalid();
                consume(REGISTER, email, null, code);
            }
            @Override public void bind(String username) { attach(username, email); }
        };
    }

    /** Binds or replaces the address; returns the previous one (null when there was none). */
    public String bind(String username, String typedEmail, String code) {
        requireAvailable();
        String email = MailService.normalizeAddress(typedEmail);
        if (email == null) throw bad("EMAIL_INVALID", "邮箱格式不正确。");
        return tx.execute(status -> {
            consume(BIND, email, username, code);
            String previous = email(username);
            attach(username, email);
            return previous;
        });
    }

    /** Removes the address; returns it (null when nothing was bound). */
    public String unbind(String username) {
        requireAvailable();
        return tx.execute(status -> {
            String previous = email(username);
            if (previous != null) jdbc.update("UPDATE closet_user SET email=NULL,email_bound_at_ms=NULL WHERE username=?", username);
            return previous;
        });
    }

    /** Resolves the login to an enabled, bound account and checks its RESET code; the caller sets the password in the same transaction. */
    public Account consumeReset(String login, String code) {
        requireAvailable();
        var account = resetAccount(login == null ? "" : login.strip());
        if (account == null) throw codeInvalid();
        consume(RESET, account.email(), account.username(), code);
        return account;
    }

    /**
     * Security notice to the address (design §4.4); never throws and never blocks the request. Not subject to the mailbox limit:
     * only the account owner's own actions (or a successful reset) trigger it, and it must not be lost behind the code just sent.
     */
    public void notify(String email, String event) {
        if (email == null || !available()) return;
        try { deliver(email, MailPurpose.SECURITY_NOTICE, MailTemplate.SECURITY_NOTICE, Map.of("event", event), clock.getAsLong(), false); }
        catch (RuntimeException e) { log.warn("security notice not sent cause={}", e.getClass().getSimpleName()); }
    }

    public TransactionTemplate transactions() { return tx; }

    /** Janitor work; public for tests. */
    public void purge(long nowMs) {
        jdbc.update("DELETE FROM email_code WHERE expires_at_ms<?", nowMs - DAY);
        jdbc.update("DELETE FROM email_code_attempt WHERE attempted_at_ms<?", nowMs - DAY - HOUR);
    }

    // ---- internals -----------------------------------------------------------------------------------------------------------

    private Account resetAccount(String login) {
        if (login.isEmpty()) return null;
        List<Account> rows;
        if (login.indexOf('@') >= 0) {
            String email = MailService.normalizeAddress(login);
            if (email == null) return null;
            rows = jdbc.query("SELECT username,email FROM closet_user WHERE email=? AND enabled=1", (r, n) -> new Account(r.getString(1), r.getString(2)), email);
        } else {
            rows = jdbc.query("SELECT username,email FROM closet_user WHERE username=? AND enabled=1 AND email IS NOT NULL",
                    (r, n) -> new Account(r.getString(1), r.getString(2)), login);
        }
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private boolean emailTaken(String email) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM closet_user WHERE email=?", Integer.class, email);
        return count != null && count > 0;
    }

    /** Unique index decides races: a duplicate fails the surrounding transaction as an invalid code, never silently. */
    private void attach(String username, String email) {
        try {
            if (jdbc.update("UPDATE closet_user SET email=?,email_bound_at_ms=? WHERE username=?", email, clock.getAsLong(), username) != 1)
                throw codeInvalid();
        } catch (DuplicateKeyException e) { throw codeInvalid(); }
    }

    /** Creates a fresh code (older open codes of the same purpose, address and account stop working) and mails it, if the mailbox allows. */
    private void issueCode(String purpose, String email, String username, String address, MailPurpose mailPurpose, MailTemplate template, long now) {
        if (!mailboxAllows(email, now)) return;
        String digest = emailDigest(email), id = UUID.randomUUID().toString();
        String code = String.format("%06d", random.nextInt(1_000_000));
        tx.executeWithoutResult(status -> {
            if (username == null) jdbc.update("UPDATE email_code SET consumed_at_ms=? WHERE purpose=? AND email_digest=? AND username IS NULL AND consumed_at_ms IS NULL",
                    now, purpose, digest);
            else jdbc.update("UPDATE email_code SET consumed_at_ms=? WHERE purpose=? AND email_digest=? AND username=? AND consumed_at_ms IS NULL",
                    now, purpose, digest, username);
            jdbc.update("INSERT INTO email_code(id,purpose,email_digest,username,code_hash,attempts,expires_at_ms,consumed_at_ms,created_at_ms,requester_digest) "
                    + "VALUES(?,?,?,?,?,0,?,NULL,?,?)", id, purpose, digest, username, codeHash(id, code), now + CODE_TTL_MINUTES * MINUTE, now,
                    keys.throttleKey("email-addr:" + (address == null ? "" : address)));
        });
        var result = mail.send(mailPurpose, email, template, Map.of("code", code));
        if (result != MailService.Result.ACCEPTED) log.warn("email code not mailed purpose={} result={}", purpose, result);
    }

    /** {@code limited}: mails anyone can trigger for an address (codes, "already registered") go through the mailbox limit. */
    private void deliver(String email, MailPurpose purpose, MailTemplate template, Map<String, String> params, long now, boolean limited) {
        if (limited && !mailboxAllows(email, now)) return;
        var values = new java.util.HashMap<>(params);
        values.putIfAbsent("time", mail.formatTime(now));
        var result = mail.send(purpose, email, template, values);
        if (result != MailService.Result.ACCEPTED) log.warn("account mail not sent purpose={} result={}", purpose, result);
    }

    /** The mailbox's own limit (60 s / 1 h / 1 day), whoever asked; checked and booked silently so the answer stays the same. */
    private boolean mailboxAllows(String email, long now) {
        var limits = typedLimits("box:" + keys.throttleKey("email-box:" + email), now);
        synchronized (limitLock) {
            Boolean allowed = tx.execute(status -> {
                for (var limit : limits) if (retryAfter(limit, now) > 0) return false;
                jdbc.update("INSERT INTO email_code_attempt(bucket_key,attempted_at_ms) VALUES(?,?)", limits.getFirst().bucket(), now);
                return true;
            });
            if (!Boolean.TRUE.equals(allowed)) log.info("account mail skipped reason=mailbox-limit");
            return Boolean.TRUE.equals(allowed);
        }
    }

    /**
     * Checks the latest open code; a wrong code costs one of {@link #MAX_ATTEMPTS} attempts in its own transaction (kept even when
     * the caller's transaction rolls back), a right one is consumed in the caller's transaction.
     */
    private void consume(String purpose, String email, String username, String code) {
        String typed = code == null ? "" : code.strip();
        long now = clock.getAsLong();
        String digest = emailDigest(email);
        String sql = "SELECT id,code_hash FROM email_code WHERE purpose=? AND email_digest=? AND consumed_at_ms IS NULL AND expires_at_ms>? AND attempts<?"
                + (username == null ? " AND username IS NULL" : " AND username=?") + " ORDER BY created_at_ms DESC, id DESC LIMIT 1";
        Object[] args = username == null ? new Object[]{purpose, digest, now, MAX_ATTEMPTS} : new Object[]{purpose, digest, now, MAX_ATTEMPTS, username};
        var rows = jdbc.query(sql, (r, n) -> new String[]{r.getString(1), r.getString(2)}, args);
        if (rows.isEmpty()) throw codeInvalid();
        String id = rows.getFirst()[0], stored = rows.getFirst()[1];
        boolean match = typed.matches("[0-9]{6}")
                && MessageDigest.isEqual(codeHash(id, typed).getBytes(StandardCharsets.US_ASCII), stored.getBytes(StandardCharsets.US_ASCII));
        if (!match) {
            separate.executeWithoutResult(status -> {
                jdbc.update("UPDATE email_code SET attempts=attempts+1 WHERE id=?", id);
                jdbc.update("UPDATE email_code SET consumed_at_ms=? WHERE id=? AND attempts>=? AND consumed_at_ms IS NULL", now, id, MAX_ATTEMPTS);
            });
            throw codeInvalid();
        }
        if (jdbc.update("UPDATE email_code SET consumed_at_ms=? WHERE id=? AND consumed_at_ms IS NULL", now, id) != 1) throw codeInvalid();
    }

    private List<Limit> typedLimits(String bucket, long now) {
        return List.of(new Limit(bucket, 1, now - MINUTE), new Limit(bucket, 5, now - HOUR), new Limit(bucket, 10, now - DAY));
    }
    private Limit addressLimit(String address, long now) {
        return new Limit("addr:" + keys.throttleKey("email-addr:" + (address == null ? "" : address)), 10, now - HOUR);
    }

    /** All limits checked, then every bucket booked once, atomically; 429 with the longest wait when any is full. */
    private void book(List<Limit> limits, long now) {
        synchronized (limitLock) {
            tx.executeWithoutResult(status -> {
                long wait = 0;
                for (var limit : limits) wait = Math.max(wait, retryAfter(limit, now));
                if (wait > 0) throw throttled(wait);
                for (String bucket : new LinkedHashSet<>(limits.stream().map(Limit::bucket).toList()))
                    jdbc.update("INSERT INTO email_code_attempt(bucket_key,attempted_at_ms) VALUES(?,?)", bucket, now);
            });
        }
    }

    /** Seconds until one more attempt fits, or 0. A window that starts at midnight waits until the next midnight. */
    private long retryAfter(Limit limit, long now) {
        var times = jdbc.queryForList("SELECT attempted_at_ms FROM email_code_attempt WHERE bucket_key=? AND attempted_at_ms>=? "
                + "ORDER BY attempted_at_ms DESC LIMIT 1 OFFSET ?", Long.class, limit.bucket(), limit.windowStartMs(), limit.max() - 1);
        if (times.isEmpty()) return 0;
        long until = limit.bucket().equals("anon:day") ? startOfToday(now) + DAY : times.getFirst() + (now - limit.windowStartMs());
        return Math.max(1, (until - now + 999) / 1000);
    }

    private String emailDigest(String email) { return keys.throttleKey("email:" + email); }
    private String codeHash(String id, String code) { return keys.throttleKey("email-code-hash:" + id + ":" + code); }
    private static long startOfToday(long now) {
        return java.time.Instant.ofEpochMilli(now).atZone(QuotaPolicy.ZONE).toLocalDate().atStartOfDay(QuotaPolicy.ZONE).toInstant().toEpochMilli();
    }

    private String requireEmail(String typed) {
        String email = MailService.normalizeAddress(typed);
        if (email == null) throw bad("EMAIL_INVALID", "邮箱格式不正确。");
        return email;
    }
    private void requireAvailable() {
        if (!available()) throw new ProcessingException(HttpStatus.NOT_FOUND, "EMAIL_DISABLED", "邮件功能未开启。");
    }

    /** Thrown with {@link #retryAfterSeconds()} for the 429 body. */
    public static final class Throttled extends ProcessingException {
        private final long seconds;
        Throttled(long seconds) { super(HttpStatus.TOO_MANY_REQUESTS, THROTTLED, "请求太频繁，请稍后再试"); this.seconds = seconds; retryAfter(Long.toString(seconds)); }
        public long retryAfterSeconds() { return seconds; }
    }
    private static Throttled throttled(long seconds) { return new Throttled(seconds); }
    static ProcessingException codeInvalid() { return new ProcessingException(HttpStatus.BAD_REQUEST, CODE_INVALID, "验证码不正确或已失效"); }
    private static ProcessingException bad(String code, String message) { return new ProcessingException(HttpStatus.BAD_REQUEST, code, message); }
}
