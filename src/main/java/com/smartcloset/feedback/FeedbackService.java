package com.smartcloset.feedback;

import com.smartcloset.persistence.SqlDialect;
import com.smartcloset.BuildInfo;
import com.smartcloset.image.ProcessingException;
import com.smartcloset.notification.NotificationService;
import com.smartcloset.security.AuditKey;
import com.smartcloset.security.UserKeys;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.validation.constraints.NotNull;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * User feedback (docs/design/2026-11-23-用户反馈：匿名提交与后台处理设计.md). Who submits is decided by the session only: a signed-in
 * account by default (ACCOUNT), signed in without the account attached (HIDDEN: no username stored, still limited per account), or
 * signed out (ANONYMOUS: proof of work, per-address and site-wide limits, at most one link). No IP, user agent or picture is stored;
 * the throttle keeps digests only. Replies go to ACCOUNT feedback alone and reach the user as an in-site notification.
 */
@Service
public class FeedbackService {
    public static final List<String> CATEGORIES = List.of("PROBLEM", "IDEA", "OTHER");
    public static final List<String> STATUSES = List.of("NEW", "PROCESSING", "RESOLVED", "CLOSED");
    public static final List<String> SUBMITTERS = List.of("ACCOUNT", "HIDDEN", "ANONYMOUS");
    public static final List<String> PLATFORMS = List.of("MOBILE", "DESKTOP", "PWA");
    public static final int MIN_CONTENT = 5, MAX_CONTENT = 1000, MAX_CONTACT = 100, MAX_REPLY = 1000, MAX_NOTE = 1000;
    static final long HOUR = 3_600_000L, DAY = 24 * HOUR, DEDUPE_WINDOW_MS = 10 * 60_000L;
    private static final Logger log = LoggerFactory.getLogger(FeedbackService.class);
    private static final Pattern PAGE = Pattern.compile("/[A-Za-z0-9/:_.-]{0,99}");
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9._+-]{1,40}");
    private static final Pattern LINK = Pattern.compile("(?i)https?://|www\\.");

    public record Submission(String category, String content, String contact, String page, String platform, String webVersion,
                             Boolean attachAccount, String challenge, String nonce) {}
    /** {@code id} only for ACCOUNT feedback: the others cannot be looked up again by whoever sent them. */
    public record Receipt(String id, String status, String submitter, boolean duplicate) {}
    public record Options(boolean enabled, boolean anonymousEnabled, boolean signedIn, int maxLength) {}
    public record Mine(String id, String category, String content, String status, String reply, Long repliedAtMs, long createdAtMs, long updatedAtMs) {}
    public record MinePage(List<Mine> items, int page, int size, long total) {}
    public record Managed(String id, long createdAtMs, long updatedAtMs, long revision, String category, String status, String submitter,
                          String username, String userKey, String content, String contact, String page, String platform,
                          String webVersion, String serverVersion, String reply, Long repliedAtMs, String note) {}
    public record ManagedPage(List<Managed> items, int page, int size, long total, Map<String, Long> counts) {}
    public record Query(String status, String category, String submitter, String q, Long fromMs, Long toMs, int page, int size) {}
    /** Management edit: absent fields stay, an empty reply or note clears it. */
    public record Edit(@NotNull Long revision, String status, String reply, String note) {}
    public record Settings(boolean anonymousEnabled, boolean defaultAnonymousEnabled, long revision, long updatedAtMs) {}
    public record SettingsChange(@NotNull Boolean anonymousEnabled, @NotNull Long revision) {}

    private record Limit(String bucket, int max, long windowMs) {}
    private record Row(String id, String submitter, String username, String status, String reply, Long repliedAtMs, String note, long revision) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final FeedbackProperties properties;
    private final FeedbackChallenges challenges;
    private final AuditKey keys;
    private final UserKeys userKeys;
    private final NotificationService notifications;
    private final LongSupplier clock;
    private final Object lock = new Object();
    private ScheduledExecutorService janitor;

    @Autowired
    public FeedbackService(JdbcTemplate db, PlatformTransactionManager transactions, FeedbackProperties properties, FeedbackChallenges challenges,
                           AuditKey keys, UserKeys userKeys, NotificationService notifications) {
        this(db, transactions, properties, challenges, keys, userKeys, notifications, System::currentTimeMillis);
    }
    FeedbackService(JdbcTemplate db, PlatformTransactionManager transactions, FeedbackProperties properties, FeedbackChallenges challenges,
                    AuditKey keys, UserKeys userKeys, NotificationService notifications, LongSupplier clock) {
        this.db = db; this.tx = new TransactionTemplate(transactions); this.properties = properties; this.challenges = challenges;
        this.keys = keys; this.userKeys = userKeys; this.notifications = notifications; this.clock = clock;
    }

    @PostConstruct void start() {
        janitor = Executors.newSingleThreadScheduledExecutor(r -> { var t = new Thread(r, "feedback-janitor"); t.setDaemon(true); return t; });
        janitor.scheduleWithFixedDelay(() -> {
            try { sweep(clock.getAsLong()); } catch (RuntimeException e) { log.warn("feedback clean-up failed: {}", e.getClass().getSimpleName()); }
        }, 1, 10, TimeUnit.MINUTES);
    }
    @PreDestroy void stop() { if (janitor != null) janitor.shutdownNow(); }

    public boolean enabled() { return properties.enabled(); }

    public Options options(String username) {
        boolean on = properties.enabled();
        return new Options(on, on && settings().anonymousEnabled(), username != null, MAX_CONTENT);
    }

    public FeedbackChallenges.Challenge challenge() {
        requireEnabled();
        if (!settings().anonymousEnabled()) throw anonymousClosed();
        return challenges.issue();
    }

    /** Validates, checks the proof of work (signed out), answers a repeat with the stored item, applies the limits and stores. */
    public Receipt submit(Submission s, String username, String address) {
        requireEnabled();
        if (s == null) throw invalid("请写下你想反馈的内容。");
        String category = s.category() == null ? null : s.category().strip().toUpperCase(Locale.ROOT);
        if (category == null || !CATEGORIES.contains(category)) throw invalid("请选一个反馈类型。");
        String content = clean(s.content(), true);
        int length = content.codePointCount(0, content.length());
        if (length < MIN_CONTENT) throw invalid("多写几个字吧，至少 " + MIN_CONTENT + " 个字。");
        if (length > MAX_CONTENT) throw invalid("最多写 " + MAX_CONTENT + " 个字。");
        boolean signedIn = username != null;
        String submitter = !signedIn ? "ANONYMOUS" : Boolean.FALSE.equals(s.attachAccount()) ? "HIDDEN" : "ACCOUNT";
        boolean withAccount = "ACCOUNT".equals(submitter);
        String contact = null;
        if (!withAccount && s.contact() != null && !s.contact().isBlank()) {
            contact = s.contact().strip();
            if (contact.codePointCount(0, contact.length()) > MAX_CONTACT || contact.chars().anyMatch(Character::isISOControl))
                throw invalid("联系方式最多 " + MAX_CONTACT + " 个字，写在一行里。");
        }
        if (!withAccount && links(content) > 1) throw new ProcessingException(HttpStatus.BAD_REQUEST, "FEEDBACK_LINKS", "最多放一个链接。");
        String page = s.page() != null && PAGE.matcher(s.page()).matches() ? s.page() : null;
        String platform = s.platform() != null && PLATFORMS.contains(s.platform()) ? s.platform() : null;
        String webVersion = s.webVersion() != null && VERSION.matcher(s.webVersion()).matches() ? s.webVersion() : null;
        if (!signedIn) {
            if (!settings().anonymousEnabled()) throw anonymousClosed();
            challenges.consume(s.challenge(), s.nonce());
        }
        String actor = signedIn ? "u:" + username.toLowerCase(Locale.ROOT) : "a:" + (address == null ? "" : address);
        String dedupe = keys.throttleKey("feedback-dedupe:" + actor + "\u0000" + category + "\u0000" + content);
        List<Limit> limits = signedIn
                ? List.of(new Limit("acct:" + keys.throttleKey("feedback-user:" + username.toLowerCase(Locale.ROOT)), properties.accountDaily(), DAY))
                : anonymousLimits(address);
        String stored = contact;
        synchronized (lock) {
            return tx.execute(status -> {
                long now = clock.getAsLong();
                var repeat = db.queryForList("SELECT id FROM feedback WHERE dedupe_key=? AND created_at_ms>? ORDER BY created_at_ms DESC LIMIT 1",
                        String.class, dedupe, now - DEDUPE_WINDOW_MS);
                if (!repeat.isEmpty()) return new Receipt(withAccount ? repeat.getFirst() : null, "NEW", submitter, true);
                long wait = 0;
                for (var limit : limits) wait = Math.max(wait, retryAfterSeconds(limit, now));
                if (wait > 0) throw new ProcessingException(HttpStatus.TOO_MANY_REQUESTS, "FEEDBACK_RATE_LIMITED", "提交得有点频繁，稍后再试。")
                        .retryAfter(Long.toString(wait));
                for (String bucket : new LinkedHashSet<>(limits.stream().map(Limit::bucket).toList()))
                    db.update("INSERT INTO feedback_attempt(bucket_key,attempted_at_ms) VALUES(?,?)", bucket, now);
                String id = UUID.randomUUID().toString();
                db.update("INSERT INTO feedback(id,submitter,username,category,content,contact,page,platform,web_version,server_version,status,dedupe_key,revision,created_at_ms,updated_at_ms) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,'NEW',?,1,?,?)",
                        id, submitter, withAccount ? username : null, category, content, stored, page, platform, webVersion,
                        cut(BuildInfo.version(), 40), dedupe, now, now);
                return new Receipt(withAccount ? id : null, "NEW", submitter, false);
            });
        }
    }

    public MinePage mine(String username, int page, int size) {
        requireEnabled();
        int p = Math.max(1, page), n = Math.clamp(size, 1, 50);
        Long total = db.queryForObject("SELECT COUNT(*) FROM feedback WHERE username=? AND submitter='ACCOUNT'", Long.class, username);
        var items = db.query("SELECT id,category,content,status,reply,replied_at_ms,created_at_ms,updated_at_ms FROM feedback "
                + "WHERE username=? AND submitter='ACCOUNT' ORDER BY created_at_ms DESC, id LIMIT ? OFFSET ?",
                (r, i) -> new Mine(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), nullableLong(r, 6), r.getLong(7), r.getLong(8)),
                username, n, (long) (p - 1) * n);
        return new MinePage(items, p, n, total == null ? 0 : total);
    }

    // ---- management -------------------------------------------------------------------------------------------------------

    public ManagedPage list(Query query) {
        if (query.status() != null && !STATUSES.contains(query.status())) throw invalid("status 取值不正确。");
        if (query.category() != null && !CATEGORIES.contains(query.category())) throw invalid("category 取值不正确。");
        if (query.submitter() != null && !SUBMITTERS.contains(query.submitter())) throw invalid("submitter 取值不正确。");
        var where = new StringBuilder(" WHERE 1=1");
        var args = new ArrayList<Object>();
        if (query.category() != null) { where.append(" AND category=?"); args.add(query.category()); }
        if (query.submitter() != null) { where.append(" AND submitter=?"); args.add(query.submitter()); }
        if (query.fromMs() != null) { where.append(" AND created_at_ms>=?"); args.add(query.fromMs()); }
        if (query.toMs() != null) { where.append(" AND created_at_ms<?"); args.add(query.toMs()); }
        if (query.q() != null && !query.q().isBlank()) {
            String like = "%" + query.q().strip().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            where.append(" AND (LOWER(content) LIKE ? ESCAPE '\\' OR LOWER(COALESCE(reply,'')) LIKE ? ESCAPE '\\' OR LOWER(COALESCE(note,'')) LIKE ? ESCAPE '\\')");
            args.add(like); args.add(like); args.add(like);
        }
        var counts = new LinkedHashMap<String, Long>();
        for (String s : STATUSES) counts.put(s, 0L);
        db.query("SELECT status, COUNT(*) FROM feedback" + where + " GROUP BY status", (ResultSet r) -> { counts.put(r.getString(1), r.getLong(2)); }, args.toArray());
        if (query.status() != null) { where.append(" AND status=?"); args.add(query.status()); }
        int p = Math.max(1, query.page()), n = Math.clamp(query.size(), 1, 100);
        Long total = db.queryForObject("SELECT COUNT(*) FROM feedback" + where, Long.class, args.toArray());
        var pageArgs = new ArrayList<>(args); pageArgs.add(n); pageArgs.add((long) (p - 1) * n);
        var items = db.query(MANAGED + where + " ORDER BY created_at_ms DESC, id LIMIT ? OFFSET ?", this::managed, pageArgs.toArray());
        return new ManagedPage(items, p, n, total == null ? 0 : total, counts);
    }

    public Managed edit(String id, Edit edit) {
        var row = row(id);
        if (edit.revision() == null || edit.revision() != row.revision()) throw conflict();
        String status = edit.status() == null ? row.status() : edit.status();
        if (!STATUSES.contains(status)) throw invalid("status 取值不正确。");
        String reply = row.reply();
        if (edit.reply() != null) {
            String value = clean(edit.reply(), true);
            if (!value.isEmpty() && !"ACCOUNT".equals(row.submitter()))
                throw new ProcessingException(HttpStatus.CONFLICT, "FEEDBACK_REPLY_UNAVAILABLE", "这条反馈没有附带账号，没法回复。");
            if (value.codePointCount(0, value.length()) > MAX_REPLY) throw invalid("回复最多 " + MAX_REPLY + " 个字。");
            reply = value.isEmpty() ? null : value;
        }
        String note = row.note();
        if (edit.note() != null) {
            String value = clean(edit.note(), true);
            if (value.codePointCount(0, value.length()) > MAX_NOTE) throw invalid("备注最多 " + MAX_NOTE + " 个字。");
            note = value.isEmpty() ? null : value;
        }
        boolean replied = !Objects.equals(reply, row.reply());
        long now = clock.getAsLong();
        Long repliedAt = replied ? (reply == null ? null : Long.valueOf(now)) : row.repliedAtMs();
        int changed = db.update("UPDATE feedback SET status=?, reply=?, replied_at_ms=?, note=?, revision=revision+1, updated_at_ms=? WHERE id=? AND revision=?",
                status, reply, repliedAt, note, now, id, row.revision());
        if (changed == 0) throw conflict();
        if (replied && reply != null) {
            try {
                notifications.notify(row.username(), "FEEDBACK_REPLY", "鱼搭回复了你的反馈", cut(reply, 120), "/feedback",
                        Map.of("feedbackId", id), "feedback-reply:" + id + ":" + (row.revision() + 1));
            } catch (RuntimeException e) { log.warn("feedback reply notification failed: {}", e.getClass().getSimpleName()); }
        }
        return find(id);
    }

    /** Deletes for good; returns what was deleted (submitter and status only are logged). */
    public Managed delete(String id) {
        var found = find(id);
        db.update("DELETE FROM feedback WHERE id=?", id);
        return found;
    }

    public Managed find(String id) {
        var rows = db.query(MANAGED + " WHERE id=?", this::managed, id);
        if (rows.isEmpty()) throw missing();
        return rows.getFirst();
    }

    public Settings settings() {
        var rows = readSettings();
        if (!rows.isEmpty()) return rows.getFirst();
        try {
            SqlDialect.of(db).guardedUpdate(db, "INSERT INTO feedback_setting(id,anonymous_enabled,revision,updated_at_ms) VALUES(1,?,1,?)", properties.anonymousEnabled(), clock.getAsLong());
        } catch (DuplicateKeyException raced) { /* another request wrote the defaults first */ }
        return readSettings().getFirst();
    }

    public Settings updateSettings(SettingsChange change) {
        var current = settings();
        if (change.revision() == null || change.revision() != current.revision() || change.anonymousEnabled() == null)
            throw new ProcessingException(HttpStatus.CONFLICT, "FEEDBACK_SETTINGS_CONFLICT", "设置刚被别人改过，请刷新后再改。");
        int changed = db.update("UPDATE feedback_setting SET anonymous_enabled=?, revision=revision+1, updated_at_ms=? WHERE id=1 AND revision=?",
                change.anonymousEnabled(), clock.getAsLong(), current.revision());
        if (changed == 0) throw new ProcessingException(HttpStatus.CONFLICT, "FEEDBACK_SETTINGS_CONFLICT", "设置刚被别人改过，请刷新后再改。");
        return settings();
    }

    /** Janitor work (design §7); public for tests. */
    public void sweep(long nowMs) {
        db.update("DELETE FROM feedback_attempt WHERE attempted_at_ms<=?", nowMs - DAY);
        challenges.purge(nowMs);
        db.update("UPDATE feedback SET dedupe_key=NULL WHERE dedupe_key IS NOT NULL AND created_at_ms<=?", nowMs - HOUR);
        db.update("UPDATE feedback SET contact=NULL WHERE contact IS NOT NULL AND status IN ('RESOLVED','CLOSED') AND updated_at_ms<=?",
                nowMs - properties.contactRetentionDays() * DAY);
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------------

    private static final String MANAGED = "SELECT id,created_at_ms,updated_at_ms,revision,category,status,submitter,username,content,contact,page,platform,"
            + "web_version,server_version,reply,replied_at_ms,note FROM feedback";

    private Managed managed(ResultSet r, int i) throws SQLException {
        String username = r.getString(8);
        return new Managed(r.getString(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getString(5), r.getString(6), r.getString(7),
                username, userKey(username), r.getString(9), r.getString(10), r.getString(11), r.getString(12), r.getString(13),
                r.getString(14), r.getString(15), nullableLong(r, 16), r.getString(17));
    }

    private Row row(String id) {
        var rows = db.query("SELECT id,submitter,username,status,reply,replied_at_ms,note,revision FROM feedback WHERE id=?",
                (r, i) -> new Row(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), nullableLong(r, 6), r.getString(7), r.getLong(8)), id);
        if (rows.isEmpty()) throw missing();
        return rows.getFirst();
    }

    private List<Settings> readSettings() {
        return db.query("SELECT anonymous_enabled,revision,updated_at_ms FROM feedback_setting WHERE id=1",
                (r, i) -> new Settings(r.getBoolean(1), properties.anonymousEnabled(), r.getLong(2), r.getLong(3)));
    }

    private List<Limit> anonymousLimits(String address) {
        String bucket = "addr:" + keys.throttleKey("feedback-addr:" + (address == null ? "" : address));
        return List.of(new Limit(bucket, properties.anonymousAddressHourly(), HOUR), new Limit(bucket, properties.anonymousAddressDaily(), DAY),
                new Limit("anon:all", properties.anonymousGlobalHourly(), HOUR));
    }

    /** Seconds until one more attempt fits the window, or 0 when it fits now. */
    private long retryAfterSeconds(Limit limit, long now) {
        var times = db.queryForList("SELECT attempted_at_ms FROM feedback_attempt WHERE bucket_key=? AND attempted_at_ms>? "
                + "ORDER BY attempted_at_ms DESC LIMIT 1 OFFSET ?", Long.class, limit.bucket(), now - limit.windowMs(), limit.max() - 1);
        if (times.isEmpty()) return 0;
        return Math.max(1, (times.getFirst() + limit.windowMs() - now + 999) / 1000);
    }

    private String userKey(String username) {
        if (username == null) return null;
        try { return userKeys.userKey(username); } catch (IllegalStateException noSalt) { return null; }
    }

    /** Strips the ends and drops control characters other than line breaks and tabs. */
    private static String clean(String value, boolean multiline) {
        if (value == null) return "";
        var out = new StringBuilder(value.length());
        value.replace("\r\n", "\n").codePoints().forEach(c -> {
            if (!Character.isISOControl(c) || multiline && (c == '\n' || c == '\t')) out.appendCodePoint(c);
        });
        return out.toString().strip();
    }

    static int links(String content) {
        Matcher m = LINK.matcher(content);
        int count = 0;
        while (m.find()) count++;
        return count;
    }

    private static Long nullableLong(ResultSet r, int column) throws SQLException {
        long value = r.getLong(column);
        return r.wasNull() ? null : value;
    }
    private static String cut(String value, int max) {
        if (value == null) return null;
        return value.codePointCount(0, value.length()) <= max ? value : value.substring(0, value.offsetByCodePoints(0, max)) + "…";
    }

    private void requireEnabled() {
        if (!properties.enabled()) throw new ProcessingException(HttpStatus.NOT_FOUND, "FEEDBACK_DISABLED", "反馈暂未开放。");
    }
    private static ProcessingException invalid(String message) { return new ProcessingException(HttpStatus.BAD_REQUEST, "FEEDBACK_INVALID", message); }
    private static ProcessingException anonymousClosed() {
        return new ProcessingException(HttpStatus.FORBIDDEN, "FEEDBACK_ANONYMOUS_CLOSED", "现在要登录后才能反馈。");
    }
    private static ProcessingException missing() { return new ProcessingException(HttpStatus.NOT_FOUND, "FEEDBACK_NOT_FOUND", "没有找到这条反馈。"); }
    private static ProcessingException conflict() {
        return new ProcessingException(HttpStatus.CONFLICT, "FEEDBACK_REVISION_CONFLICT", "这条反馈刚被别人改过，请刷新后再改。");
    }
}
