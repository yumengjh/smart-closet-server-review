package com.smartcloset.security;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Login and registration windows, stored in login_attempt (V44, issue #123). */
class LoginThrottleTest {
    static final AccountProperties LIMITS = new AccountProperties(null, 3, 5, 2);
    @TempDir Path dir;
    final AtomicLong now = new AtomicLong(1_000_000_000L);
    final AuditKey key = new AuditKey("test-throttle-key-0123456789", "unused");
    final DriverManagerDataSource source = migrated(new DriverManagerDataSource("jdbc:h2:mem:throttle-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", ""));
    final JdbcTemplate db = new JdbcTemplate(source);
    final LoginThrottle throttle = throttle(source, LIMITS);

    static DriverManagerDataSource migrated(DriverManagerDataSource source) {
        try {
            var script = Files.readString(Path.of("src/main/resources/db/migration/h2/V44__login_throttle.sql")).replaceAll("(?m)^--.*$", "");
            var jdbc = new JdbcTemplate(source);
            for (var statement : script.split(";")) if (!statement.isBlank()) jdbc.execute(statement.strip());
            return source;
        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }
    LoginThrottle throttle(DriverManagerDataSource source, AccountProperties limits) {
        return new LoginThrottle(limits, new JdbcTemplate(source), new DataSourceTransactionManager(source), key, now::get);
    }

    @Test void usernameAndAddressWindowSlidesAndSuccessClearsIt() {
        for (int i = 0; i < 3; i++) { assertEquals(0, throttle.loginRetryAfter("Alice", "10.0.0.1")); throttle.loginFailed("alice", "10.0.0.1"); }
        assertEquals(15 * 60, throttle.loginRetryAfter("ALICE", "10.0.0.1"));
        now.addAndGet(LoginThrottle.LOGIN_WINDOW_MS - 60_000);
        assertEquals(60, throttle.loginRetryAfter("alice", "10.0.0.1"));
        throttle.loginSucceeded("alice", "10.0.0.1");
        assertEquals(0, throttle.loginRetryAfter("alice", "10.0.0.1"));
    }

    @Test void strangersCannotLockTheAccountFromElsewhereButTheLooseCapStillHolds() {
        // A stranger guessing the victim's password locks only their own (username, address) pair.
        for (int i = 0; i < 3; i++) assertEquals(0, throttle.reserveLogin("victim", "203.0.113.9"));
        assertTrue(throttle.reserveLogin("victim", "203.0.113.9") > 0);
        assertEquals("ACCOUNT", throttle.lockScope("victim", "203.0.113.9"));
        assertEquals(0, throttle.loginRetryAfter("victim", "198.51.100.1"), "the owner's own address is not locked");
        var lock = throttle.userLock("victim");
        assertTrue(lock.locked(), "administrators still see a lock from some address");
        assertEquals(3, lock.recentFailures());
        // Spread over many addresses, the username-wide cap (10 x 3 = 30) stops the guessing everywhere.
        for (int i = 0; i < 27; i++) assertEquals(0, throttle.reserveLogin("victim", "192.0.2." + (i / 2)));
        assertTrue(throttle.loginRetryAfter("victim", "198.51.100.1") > 0);
        assertEquals(30, throttle.userLock("victim").recentFailures());
        throttle.clearUser("VICTIM");
        assertEquals(0, throttle.loginRetryAfter("victim", "203.0.113.9"), "unlock clears every address of the name");
        assertFalse(throttle.userLock("victim").locked());
    }

    @Test void addressLimitCoversManyUsernames() {
        for (int i = 0; i < 5; i++) throttle.loginFailed("user" + i, "10.0.0.9");
        assertTrue(throttle.loginRetryAfter("fresh", "10.0.0.9") > 0);
        assertEquals("ADDRESS", throttle.lockScope("fresh", "10.0.0.9"));
        assertEquals(0, throttle.loginRetryAfter("fresh", "10.0.0.8"));
        throttle.clearUser("user0");
        assertTrue(throttle.loginRetryAfter("fresh", "10.0.0.9") > 0, "unlocking a user leaves the address window alone");
    }

    @Test void windowsSurviveARestartAndStoreNoPlainNamesOrAddresses() {
        var url = "jdbc:h2:retry:" + dir.resolve("db") + ";LOCK_TIMEOUT=10000";
        var first = throttle(migrated(new DriverManagerDataSource(url, "sa", "")), LIMITS);
        for (int i = 0; i < 3; i++) assertEquals(0, first.reserveLogin("Dora", "10.1.2.3"));
        assertEquals(0, first.tryRegister("10.1.2.3"));
        assertEquals(0, first.tryRegister("10.1.2.3"));
        // A new instance on a freshly opened database file is what a restart looks like.
        var restarted = throttle(new DriverManagerDataSource(url, "sa", ""), LIMITS);
        assertEquals(15 * 60, restarted.reserveLogin("dora", "10.1.2.3"));
        assertTrue(restarted.tryRegister("10.1.2.3") > 0);
        assertTrue(restarted.userLock("dora").locked());
        var stored = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""))
                .queryForList("SELECT bucket_key || ' ' || COALESCE(subject_key, '') FROM login_attempt", String.class);
        assertFalse(stored.isEmpty());
        for (var row : stored) {
            assertFalse(row.contains("10.1.2.3") || row.toLowerCase().contains("dora"), row);
            assertTrue(row.matches("(ua|u|a|r):[0-9a-f]{32} ([0-9a-f]{32})?"), row);
        }
    }

    @Test void expiredRowsArePurged() {
        throttle.loginFailed("erin", "10.0.0.4");
        assertEquals(0, throttle.tryRegister("10.0.0.4"));
        now.addAndGet(LoginThrottle.REGISTER_WINDOW_MS - 1);
        assertEquals(0, throttle.purge(now.get()));
        now.addAndGet(1);
        assertEquals(4, throttle.purge(now.get()));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM login_attempt", Integer.class));
    }

    @Test void registrationIsCountedPerAddressAndHour() {
        assertEquals(0, throttle.tryRegister("10.0.0.3"));
        assertEquals(0, throttle.tryRegister("10.0.0.3"));
        assertTrue(throttle.tryRegister("10.0.0.3") > 0);
        assertEquals(0, throttle.tryRegister("10.0.0.30"));
        now.addAndGet(LoginThrottle.REGISTER_WINDOW_MS);
        assertEquals(0, throttle.tryRegister("10.0.0.3"));
    }

    @Test void defaultsToInviteRegistrationAndATenfoldAccountCap() {
        var defaults = new AccountProperties(null, null, null, null);
        assertEquals(AccountProperties.Registration.INVITE, defaults.registration());
        assertEquals(50, defaults.loginMaxFailuresPerAccount());
    }

    @Test void inviteCodesAreNormalizedAndDeviceLabelsAreCoarse() {
        assertEquals("ABCD2345WXYZ", RegistrationService.normalize(" abcd-2345 wxyz "));
        assertNull(RegistrationService.normalize("ABCD-2345-WXY0"));
        assertEquals("Edge · Windows", ClosetSessionRevoker.device("Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/130.0 Safari/537.36 Edg/130.0"));
        assertEquals("Chrome · Android", ClosetSessionRevoker.device("Mozilla/5.0 (Linux; Android 14) Chrome/130.0 Mobile Safari/537.36"));
        assertEquals("未知设备", ClosetSessionRevoker.device(null));
        assertThrows(IllegalArgumentException.class, () -> ClosetAccountService.normalizeDisplayName("a‮b"));
        assertNull(ClosetAccountService.normalizeDisplayName("   "));
    }

    @Test void concurrentReservationsAreBoundedByTheDatabase() throws Exception {
        // Two instances on one database (as after a restart, or two nodes) share the bound too.
        var other = throttle(source, LIMITS);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(20);
        try {
            var gate = new java.util.concurrent.CountDownLatch(1);
            var futures = new java.util.ArrayList<java.util.concurrent.Future<Long>>();
            for (int i = 0; i < 20; i++) {
                var target = i % 2 == 0 ? throttle : other;
                futures.add(pool.submit(() -> { gate.await(); return target.reserveLogin("alice", "10.0.0.1"); }));
            }
            gate.countDown();
            int allowed = 0;
            for (var future : futures) if (future.get() == 0) allowed++;
            assertEquals(3, allowed);
            assertEquals(3, throttle.userLock("alice").recentFailures());
        } finally { pool.shutdownNow(); }
    }

    @Test void verifiedPasswordGivesBackTheAddressSlotAndClearsThePair() {
        for (int round = 0; round < 20; round++) {
            assertEquals(0, throttle.reserveLogin("user" + round, "10.0.0.5"), "successful logins must not eat the address limit");
            throttle.loginSucceeded("user" + round, "10.0.0.5");
        }
        assertEquals(0, throttle.reserveLogin("bob", "10.0.0.6"));
        assertEquals(0, throttle.reserveLogin("bob", "10.0.0.6"));
        throttle.loginSucceeded("bob", "10.0.0.6");
        assertEquals(1, throttle.userLock("bob").recentFailures(), "the success gives back its own slot, earlier failures stay in the name-wide window");
        for (int i = 0; i < 3; i++) assertEquals(0, throttle.reserveLogin("bob", "10.0.0.6"));
        assertTrue(throttle.reserveLogin("bob", "10.0.0.6") > 0, "limit reached: further attempts are refused without being verified");
    }

    @Test void refusedAttemptsDoNotExtendTheWindow() {
        for (int i = 0; i < 3; i++) assertEquals(0, throttle.reserveLogin("carol", "10.0.0.7"));
        long first = throttle.reserveLogin("carol", "10.0.0.7");
        assertTrue(first > 0);
        now.addAndGet(60_000);
        assertEquals(first - 60, throttle.reserveLogin("carol", "10.0.0.7"));
    }
}
