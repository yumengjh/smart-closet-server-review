package com.smartcloset.security;

import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ClosetAccountService {
    public record Account(String username, String role, boolean mustChangePassword, boolean enabled) {}
    public record Profile(String username, String displayName, String role, boolean enabled, boolean mustChangePassword, long createdAtMs,
            Long lastLoginAtMs, String registeredVia, Long deactivatedAtMs, String avatar, Long purgeAtMs, boolean closedByAdmin) {}
    public record Retired(String digest, long purgedAtMs) {}
    private static final String TEMPORARY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final ClosetSessionRevoker sessions;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private org.springframework.context.ApplicationEventPublisher lifecycle;
    public record Disabled(String username) {}
    /** Absent only in hand-built instances (unit tests), which then skip the retired-name check. */
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private AuditKey digests;
    private int closingDays = 15;
    @org.springframework.beans.factory.annotation.Autowired
    void setClosingDays(@org.springframework.beans.factory.annotation.Value("${closet.account.closing-days:15}") int days) {
        if (days < 1) throw new IllegalArgumentException("closet.account.closing-days 至少为 1 天。");
        closingDays = days;
    }
    public int closingDays() { return closingDays; }
    public ClosetAccountService(JdbcTemplate jdbc, PasswordEncoder passwords, ClosetSessionRevoker sessions) {
        this.jdbc = jdbc; this.passwords = passwords; this.sessions = sessions;
    }

    public Account find(String username) {
        var rows = jdbc.query("SELECT username,role,must_change_password,enabled FROM closet_user WHERE username=?",
                (r,n) -> new Account(r.getString(1), r.getString(2), r.getInt(3) != 0, r.getInt(4) != 0), username);
        if (rows.isEmpty()) return null;
        return rows.getFirst();
    }
    public List<Account> list() {
        return jdbc.query("SELECT username,role,must_change_password,enabled FROM closet_user ORDER BY username",
                (r,n) -> new Account(r.getString(1), r.getString(2), r.getInt(3) != 0, r.getInt(4) != 0));
    }
    public void create(String username, String rawPassword, String role) { create(username, rawPassword, role, null, "ADMIN", null, true); }
    /** Usernames stay case-sensitive keys, but a new account may not differ from an existing one only by case. */
    public void create(String username, String rawPassword, String role, String displayName, String registeredVia, String inviteId, boolean mustChangePassword) {
        validate(username, rawPassword);
        if (!List.of("ADMIN", "USER").contains(role)) throw new IllegalArgumentException("role must be ADMIN or USER");
        if (taken(username)) throw new UsernameTakenException(username);
        // The pre-check only gives an early answer; the unique username_key index decides concurrent attempts (issue #152).
        try {
            jdbc.update("INSERT INTO closet_user(username,username_key,password_hash,role,must_change_password,enabled,created_at_ms,display_name,registered_via,invite_id,avatar) VALUES(?,?,?,?,?,1,?,?,?,?,?)",
                    username, usernameKey(username), passwords.encode(rawPassword), role, mustChangePassword ? 1 : 0, System.currentTimeMillis(),
                    normalizeDisplayName(displayName), registeredVia, inviteId, AccountAvatars.random());
        } catch (org.springframework.dao.DuplicateKeyException e) { throw new UsernameTakenException(username); }
    }
    /** Case-folded form stored in the unique {@code username_key} column. */
    public static String usernameKey(String username) { return username.toLowerCase(java.util.Locale.ROOT); }
    public boolean taken(String username) {
        return username != null && jdbc.queryForObject("SELECT COUNT(*) FROM closet_user WHERE LOWER(username)=?", Integer.class, usernameKey(username)) > 0
                || username != null && usernameKey(username).startsWith(DELETED_PREFIX)
                || username != null && digests != null && jdbc.queryForObject("SELECT COUNT(*) FROM retired_username WHERE username_digest=?", Integer.class, retiredDigest(username)) > 0;
    }
    /** Random name that keeps the bookkeeping records of one deleted account together. */
    public static final String DELETED_PREFIX = "deleted-";
    public static boolean isDeletedAlias(String owner) { return owner != null && owner.matches(DELETED_PREFIX + "[0-9a-f]{10}"); }
    /** Keyed digest of a deleted account's name: enough to refuse the name, not enough to read it back. */
    public String retiredDigest(String username) { return digests.throttleKey("retired-username:" + usernameKey(username)); }
    public void retire(String username, long now) {
        if (jdbc.queryForObject("SELECT COUNT(*) FROM retired_username WHERE username_digest=?", Integer.class, retiredDigest(username)) == 0)
            jdbc.update("INSERT INTO retired_username(username_digest,purged_at_ms) VALUES(?,?)", retiredDigest(username), now);
    }
    public List<Retired> retired() {
        return jdbc.query("SELECT username_digest,purged_at_ms FROM retired_username ORDER BY username_digest", (r, n) -> new Retired(r.getString(1), r.getLong(2)));
    }
    public Profile profile(String username) {
        var rows = jdbc.query("SELECT username,display_name,role,enabled,must_change_password,created_at_ms,last_login_at_ms,registered_via,deactivated_at_ms,avatar,purge_at_ms,closed_by_admin FROM closet_user WHERE username=?",
                (r, n) -> new Profile(r.getString(1), r.getString(2), r.getString(3), r.getInt(4) != 0, r.getInt(5) != 0, r.getLong(6),
                        r.getObject(7, Long.class), r.getString(8), r.getObject(9, Long.class), AccountAvatars.resolve(r.getString(10), r.getString(1)), r.getObject(11, Long.class), r.getInt(12) != 0), username);
        return rows.isEmpty() ? null : rows.getFirst();
    }
    public String displayName(String username) {
        var rows = jdbc.query("SELECT display_name FROM closet_user WHERE username=?", (r, n) -> r.getString(1), username);
        return rows.isEmpty() ? null : rows.getFirst();
    }
    public void updateDisplayName(String username, String displayName) {
        if (jdbc.update("UPDATE closet_user SET display_name=? WHERE username=?", normalizeDisplayName(displayName), username) != 1)
            throw new IllegalArgumentException("账号不存在：" + username);
    }
    public void updateAvatar(String username, String avatar) {
        if (avatar == null || !AccountAvatars.KEYS.contains(avatar)) throw new IllegalArgumentException("没有这个头像，请重新选择。");
        if (jdbc.update("UPDATE closet_user SET avatar=? WHERE username=?", avatar, username) != 1)
            throw new IllegalArgumentException("账号不存在：" + username);
    }
    public void recordLogin(String username) { jdbc.update("UPDATE closet_user SET last_login_at_ms=? WHERE username=?", System.currentTimeMillis(), username); }
    /**
     * Self-service closing (design 2026-12-22 §5): signed out everywhere now, deleted for good after {@link #closingDays()} days.
     * Until then the owner ({@link #reopen}) or an administrator (enabling the account) can undo it.
     */
    @Transactional
    public int deactivate(String username) { return close(username, false); }
    /**
     * An administrator closes the account for its owner (design §5.7). Same waiting period, but the owner cannot sign in to undo it:
     * otherwise a disabled user could get the account back this way.
     */
    @Transactional
    public int closeByAdmin(String username) {
        jdbc.queryForList("SELECT username FROM closet_user WHERE username=? FOR UPDATE", username);
        var profile = profile(username);
        if (profile != null && profile.deactivatedAtMs() != null) throw new AlreadyClosedException();
        return close(username, true);
    }
    private int close(String username, boolean byAdmin) {
        if (jdbc.queryForObject("SELECT COUNT(*) FROM guest_showcase WHERE owner_username=?", Integer.class, username) > 0) throw new ShowcaseAccountException();
        int revoked = setEnabled(username, false);
        long now = System.currentTimeMillis();
        jdbc.update("UPDATE closet_user SET deactivated_at_ms=?,purge_at_ms=?,closed_by_admin=? WHERE username=?", now, now + closingDays * 86_400_000L, byAdmin ? 1 : 0, username);
        if (lifecycle != null) lifecycle.publishEvent(new Disabled(username));
        return revoked;
    }
    /** The owner changed their mind. Only while closing: an account an administrator disabled stays disabled. */
    public boolean reopen(String username) {
        return jdbc.update("UPDATE closet_user SET enabled=1,deactivated_at_ms=NULL,purge_at_ms=NULL WHERE username=? AND enabled=0 AND closed_by_admin=0 AND deactivated_at_ms IS NOT NULL AND purge_at_ms>?",
                username, System.currentTimeMillis()) == 1;
    }
    /** An administrator skips the waiting period of an account that is already closed. */
    public boolean purgeNow(String username) {
        return jdbc.update("UPDATE closet_user SET purge_at_ms=? WHERE username=? AND enabled=0 AND deactivated_at_ms IS NOT NULL", System.currentTimeMillis(), username) == 1;
    }
    public static class AlreadyClosedException extends IllegalStateException {
        public AlreadyClosedException() { super("这个账号已经注销，请刷新后再看。"); }
    }
    public static class ShowcaseAccountException extends IllegalStateException {
        public ShowcaseAccountException() { super("这个账号正在作为游客展柜使用，不能注销。"); }
    }
    /** Trimmed, 1–40 code points without control characters; blank clears the name. */
    public static String normalizeDisplayName(String displayName) {
        if (displayName == null) return null;
        String value = displayName.strip();
        if (value.isEmpty()) return null;
        if (value.codePointCount(0, value.length()) > 40) throw new IllegalArgumentException("昵称最多 40 个字符。");
        if (value.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT))
            throw new IllegalArgumentException("昵称不能包含控制字符。");
        return value;
    }
    public static String temporaryPassword() {
        var out = new StringBuilder();
        for (int i = 0; i < 20; i++) out.append(TEMPORARY_ALPHABET.charAt(RANDOM.nextInt(TEMPORARY_ALPHABET.length())));
        return out.toString();
    }
    public void bootstrap(String username, String rawPassword) {
        if (find(username) == null) create(username, rawPassword, "ADMIN");
    }
    public boolean matches(String username, String rawPassword) {
        var hashes = jdbc.query("SELECT password_hash FROM closet_user WHERE username=? AND enabled=1", (r,n) -> r.getString(1), username);
        return !hashes.isEmpty() && passwords.matches(rawPassword, hashes.getFirst());
    }
    @Transactional
    public void changePassword(String username, String currentPassword, String newPassword) {
        checkPassword(newPassword);
        if (!mustChange(username) && !matches(username, currentPassword)) throw new IllegalArgumentException("当前密码不正确。");
        jdbc.update("UPDATE closet_user SET password_hash=?,must_change_password=0 WHERE username=?",
                passwords.encode(newPassword), username);
        revokePortableLinks(username);
    }
    /** Requires a password change at next login and signs the account out everywhere. Returns revoked sessions. */
    @Transactional
    public int resetPassword(String username, String rawPassword) {
        checkPassword(rawPassword);
        if (find(username) == null) throw new IllegalArgumentException("账号不存在：" + username);
        jdbc.update("UPDATE closet_user SET password_hash=?,must_change_password=1 WHERE username=?", passwords.encode(rawPassword), username);
        revokePortableLinks(username);
        int revoked=sessions.revokeAll(username);
        if(lifecycle!=null)lifecycle.publishEvent(new Disabled(username));
        return revoked;
    }
    /**
     * Password reset with an email code (design 2026-11-24 §4.4): sets the new password, clears must-change, revokes portable links
     * and signs the account out everywhere. Only enabled accounts. Returns revoked sessions.
     */
    @Transactional
    public int resetPasswordByEmail(String username, String rawPassword) {
        checkPassword(rawPassword);
        if (jdbc.update("UPDATE closet_user SET password_hash=?,must_change_password=0 WHERE username=? AND enabled=1", passwords.encode(rawPassword), username) != 1)
            throw new IllegalArgumentException("账号不存在：" + username);
        revokePortableLinks(username);
        int revoked = sessions.revokeAll(username);
        if (lifecycle != null) lifecycle.publishEvent(new Disabled(username));
        return revoked;
    }
    /** Disabling revokes portable links and every persisted session. Returns revoked sessions. */
    @Transactional
    public int setEnabled(String username, boolean enabled) {
        if (!enabled) lockAdministrators();
        var account = find(username);
        if (account == null) throw new IllegalArgumentException("账号不存在：" + username);
        if (!enabled && account.enabled() && "ADMIN".equals(account.role()) && enabledAdmins() <= 1)
            throw new LastAdminException();
        jdbc.update("UPDATE closet_user SET enabled=? WHERE username=?", enabled ? 1 : 0, username);
        if (enabled) { jdbc.update("UPDATE closet_user SET deactivated_at_ms=NULL,purge_at_ms=NULL,closed_by_admin=0 WHERE username=?", username); return 0; }
        revokePortableLinks(username);
        return sessions.revokeAll(username);
    }
    /** Role changes sign the account out because authorities are cached in the session. Returns revoked sessions. */
    @Transactional
    public int changeRole(String username, String role) {
        if (!List.of("ADMIN", "USER").contains(role)) throw new IllegalArgumentException("role must be ADMIN or USER");
        lockAdministrators();
        var account = find(username);
        if (account == null) throw new IllegalArgumentException("账号不存在：" + username);
        if (account.role().equals(role)) return 0;
        if ("ADMIN".equals(account.role()) && account.enabled() && enabledAdmins() <= 1) throw new LastAdminException();
        jdbc.update("UPDATE closet_user SET role=? WHERE username=?", role, username);
        return sessions.revokeAll(username);
    }
    public int revokeSessions(String username) {
        if (find(username) == null) throw new IllegalArgumentException("账号不存在：" + username);
        return sessions.revokeAll(username);
    }
    /**
     * Issue #151: every path that can lower the number of enabled administrators takes this one row lock before counting,
     * so two transactions demoting or disabling different administrators are serialised and the second sees the first's
     * committed change. Held until the surrounding transaction ends.
     */
    private void lockAdministrators() {
        jdbc.queryForObject("SELECT lock_key FROM closet_account_lock WHERE lock_key='ENABLED_ADMINS' FOR UPDATE", String.class);
    }
    private int enabledAdmins() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM closet_user WHERE role='ADMIN' AND enabled=1", Integer.class);
    }
    /** The last enabled administrator cannot be disabled or demoted. */
    public static class LastAdminException extends IllegalStateException {
        public LastAdminException() { super("不能禁用或降级最后一个启用的管理员。"); }
    }
    public static class UsernameTakenException extends IllegalArgumentException {
        public UsernameTakenException(String username) { super("用户名已被使用：" + username); }
    }
    public boolean mustChange(String username) {
        var account = find(username);
        return account == null || account.mustChangePassword() || !account.enabled();
    }
    public void revokePortableLinks(String username) { jdbc.update("UPDATE portable_login_link SET revoked_at_ms=? WHERE owner_username=? AND revoked_at_ms IS NULL", System.currentTimeMillis(), username); }
    private void validate(String username, String password) {
        checkUsername(username);
        checkPassword(password);
    }
    /**
     * Rules for new usernames. Issue #164: a name made only of dots or containing ".." is a URL dot segment once it is put
     * into /api/admin/users/{username}/… and can never be addressed, so it is refused. Existing accounts are not re-checked
     * (login, password change and the CLI keep working by exact name).
     */
    static void checkUsername(String username) {
        if (PresetOwner.reserved(username)) throw new IllegalArgumentException("该用户名为系统保留名称。");
        if (username == null || !username.matches("[A-Za-z0-9_.-]{2,80}"))
            throw new IllegalArgumentException("用户名需为2到80位英文字母、数字、点、下划线或短横线。");
        if (username.contains("..") || username.chars().allMatch(c -> c == '.'))
            throw new IllegalArgumentException("用户名不能只由点组成，也不能包含连续的点。");
    }
    public static final int PASSWORD_MIN_CHARS = 12, PASSWORD_MAX_BYTES = 72;
    /**
     * Issue #155: BCrypt only accepts 72 UTF-8 bytes, so that is the upper bound, counted the same way the encoder does;
     * nothing is truncated silently. The lower bound counts characters (code points).
     */
    static void checkPassword(String password) {
        if (password == null || password.codePointCount(0, password.length()) < PASSWORD_MIN_CHARS)
            throw new IllegalArgumentException("密码至少需要 12 个字符。");
        if (password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > PASSWORD_MAX_BYTES)
            throw new IllegalArgumentException("密码不能超过 72 字节（英文、数字和符号各占 1 字节，汉字通常占 3 字节，表情符号占 4 字节）。");
    }
}
