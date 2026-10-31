package com.smartcloset.security;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sliding windows for failed logins and registrations, stored in {@code login_attempt} (V44) so a restart keeps them (issue #123).
 * Login failures are counted per username + address (the lock a stranger cannot trigger from elsewhere), per username across
 * all addresses with a looser cap ({@code login-max-failures-per-account}, against spread-out brute force) and per address.
 * Names and addresses are stored only as {@link AuditKey#throttleKey(String)} digests. Check-and-book runs in its own
 * transaction that first updates the single {@code login_throttle_lock} row, so concurrent attempts are serialized by the database.
 */
@Component
public class LoginThrottle {
    private static final Logger log = LoggerFactory.getLogger(LoginThrottle.class);
    static final long LOGIN_WINDOW_MS = 15 * 60 * 1000L, REGISTER_WINDOW_MS = 60 * 60 * 1000L;
    private final AccountProperties properties;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AuditKey digests;
    private final LongSupplier clock;
    private ScheduledExecutorService janitor;

    @org.springframework.beans.factory.annotation.Autowired
    public LoginThrottle(AccountProperties properties, JdbcTemplate jdbc, PlatformTransactionManager transactions, AuditKey digests) {
        this(properties, jdbc, transactions, digests, System::currentTimeMillis);
    }
    LoginThrottle(AccountProperties properties, JdbcTemplate jdbc, PlatformTransactionManager transactions, AuditKey digests, LongSupplier clock) {
        this.properties = properties; this.jdbc = jdbc; this.digests = digests; this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
        // Never joins a caller's transaction: the booking must commit (and the lock row be released) on its own.
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @PostConstruct void start() {
        janitor = Executors.newSingleThreadScheduledExecutor(r -> { var t = new Thread(r, "login-throttle-janitor"); t.setDaemon(true); return t; });
        janitor.scheduleWithFixedDelay(() -> {
            try { purge(clock.getAsLong()); } catch (RuntimeException e) { log.warn("login throttle purge failed: {}", e.getClass().getSimpleName()); }
        }, 1, 10, TimeUnit.MINUTES);
    }
    @PreDestroy void stop() { if (janitor != null) janitor.shutdownNow(); }

    /** Deletes attempts older than the longest window; returns how many rows were removed. */
    public int purge(long nowMs) { return jdbc.update("DELETE FROM login_attempt WHERE attempted_at_ms<=?", nowMs - REGISTER_WINDOW_MS); }

    private record Buckets(String subject, String pair, String user, String address) {}
    private Buckets buckets(String username, String address) {
        String name = normalize(username), from = address == null ? "" : address;
        String subject = digests.throttleKey("user:" + name);
        return new Buckets(subject, "ua:" + digests.throttleKey("pair:" + name + "\u0000" + from), "u:" + subject, "a:" + digests.throttleKey("addr:" + from));
    }

    /** Seconds until the next login attempt of this username from this address is allowed, or 0. */
    public long loginRetryAfter(String username, String address) {
        var b = buckets(username, address);
        return Math.max(Math.max(retryAfter(b.pair(), properties.loginMaxFailures(), LOGIN_WINDOW_MS),
                        retryAfter(b.user(), properties.loginMaxFailuresPerAccount(), LOGIN_WINDOW_MS)),
                retryAfter(b.address(), properties.loginMaxFailuresPerAddress(), LOGIN_WINDOW_MS));
    }
    /** ACCOUNT when the username (from this address or overall) hit its limit, ADDRESS when only the address did. */
    public String lockScope(String username, String address) {
        var b = buckets(username, address);
        return retryAfter(b.pair(), properties.loginMaxFailures(), LOGIN_WINDOW_MS) > 0
                || retryAfter(b.user(), properties.loginMaxFailuresPerAccount(), LOGIN_WINDOW_MS) > 0 ? "ACCOUNT" : "ADDRESS";
    }
    /**
     * Atomically checks the limits and, when allowed, books this attempt as a failure before the password is verified,
     * so concurrent requests cannot all pass the check. A verified password settles the booking via {@link #loginSucceeded(String, String)}.
     */
    public long reserveLogin(String username, String address) {
        return locked(() -> {
            long wait = loginRetryAfter(username, address);
            if (wait == 0) loginFailed(username, address);
            return wait;
        });
    }
    public void loginFailed(String username, String address) {
        var b = buckets(username, address);
        long now = clock.getAsLong();
        insert(b.pair(), b.subject(), now); insert(b.user(), b.subject(), now); insert(b.address(), null, now);
    }
    /**
     * Settles a reservation after a verified password: forgets this username's failures from this address and gives back
     * this attempt's slot in the username-wide and address windows (failures from other addresses stay counted).
     */
    public void loginSucceeded(String username, String address) {
        var b = buckets(username, address);
        locked(() -> {
            jdbc.update("DELETE FROM login_attempt WHERE bucket_key=?", b.pair());
            giveBack(b.user()); giveBack(b.address());
            return null;
        });
    }

    public record UserLock(boolean locked, int recentFailures, long retryAfterSeconds) {}
    /**
     * Lock state of one username for administrators: locked when the username-wide cap is reached or the username is locked
     * from at least one address (which address is never shown or stored); recentFailures counts its failures from every address.
     */
    public UserLock userLock(String username) {
        var b = buckets(username, null);
        long since = clock.getAsLong() - LOGIN_WINDOW_MS;
        long wait = retryAfter(b.user(), properties.loginMaxFailuresPerAccount(), LOGIN_WINDOW_MS);
        for (String pair : jdbc.queryForList("SELECT bucket_key FROM login_attempt WHERE subject_key=? AND bucket_key LIKE 'ua:%' AND attempted_at_ms>? "
                + "GROUP BY bucket_key HAVING COUNT(*)>=?", String.class, b.subject(), since, properties.loginMaxFailures()))
            wait = Math.max(wait, retryAfter(pair, properties.loginMaxFailures(), LOGIN_WINDOW_MS));
        Integer failures = jdbc.queryForObject("SELECT COUNT(*) FROM login_attempt WHERE bucket_key=? AND attempted_at_ms>?", Integer.class, b.user(), since);
        return new UserLock(wait > 0, failures == null ? 0 : failures, wait);
    }
    /** Administrator unlock: forgets the username's failures from every address (address windows are unaffected). */
    public void clearUser(String username) { jdbc.update("DELETE FROM login_attempt WHERE subject_key=?", buckets(username, null).subject()); }

    /** Counts the attempt when allowed; returns seconds to wait otherwise. */
    public long tryRegister(String address) {
        String bucket = "r:" + digests.throttleKey("addr:" + (address == null ? "" : address));
        return locked(() -> {
            long wait = retryAfter(bucket, properties.registerPerAddressHourly(), REGISTER_WINDOW_MS);
            if (wait == 0) insert(bucket, null, clock.getAsLong());
            return wait;
        });
    }

    private static String normalize(String username) { return username == null ? "" : username.strip().toLowerCase(Locale.ROOT); }

    private <T> T locked(Supplier<T> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return tx.execute(status -> {
                    jdbc.update("UPDATE login_throttle_lock SET version=version+1 WHERE id=1");
                    return work.get();
                });
            } catch (PessimisticLockingFailureException e) { if (attempt >= 3) throw e; }
        }
    }

    private void insert(String bucket, String subject, long now) {
        jdbc.update("INSERT INTO login_attempt(bucket_key, subject_key, attempted_at_ms) VALUES (?,?,?)", bucket, subject, now);
    }
    private void giveBack(String bucket) {
        jdbc.update("DELETE FROM login_attempt WHERE id=(SELECT MAX(id) FROM login_attempt WHERE bucket_key=? AND attempted_at_ms>?)",
                bucket, clock.getAsLong() - LOGIN_WINDOW_MS);
    }

    /** 0 while fewer than {@code limit} attempts are in the window, else seconds until enough of them have expired. */
    private long retryAfter(String bucket, int limit, long window) {
        long now = clock.getAsLong(), since = now - window;
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM login_attempt WHERE bucket_key=? AND attempted_at_ms>?", Integer.class, bucket, since);
        if (count == null || count < limit) return 0;
        Long oldest = jdbc.queryForObject("SELECT attempted_at_ms FROM login_attempt WHERE bucket_key=? AND attempted_at_ms>? "
                + "ORDER BY attempted_at_ms, id LIMIT 1 OFFSET ?", Long.class, bucket, since, count - limit);
        return Math.max(1, (oldest + window - now + 999) / 1000);
    }
}
