package com.smartcloset.announcement;

import com.smartcloset.announcement.Announcements.Row;
import com.smartcloset.persistence.SqlDialect;
import com.smartcloset.security.AuditKey;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What the front end reports (design 5): impression, read, click and dismiss. Reports that do not fit "live for this person, placed in
 * this slot, current content version" are dropped without an error. A person's receipt per announcement, slot and version is both the
 * frequency record and the source of head counts; daily figures go to {@code announcement_stat_day}. Administrators and testing never
 * count. Signed-out visitors (login slot only) leave counts, no receipt, and are limited per address digest. No address or agent is stored.
 */
@Service
public class AnnouncementEvents {
    public static final List<String> TYPES = List.of("IMPRESSION", "READ", "CLICK", "DISMISS");
    public static final int MAX_EVENTS = 20, MAX_CLICKS_PER_DAY = 20;
    static final long IMPRESSION_WINDOW_MS = 30 * 60_000L, HOUR = 3_600_000L;
    private static final String LENIENT_VERSION = "9999.0.0";

    public record Event(String id, Integer contentVersion, String slot, String type) {}
    public record Batch(String platform, String webVersion, List<Event> events) {}

    /** The receipt as it is being changed. */
    private static final class Rc {
        String id, owner, slot; int version;
        Long firstImpression, lastImpression; LocalDate lastDay; int impressions;
        Long readAt, clickedAt, dismissedAt; boolean counted; boolean dirty;
    }

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Announcements announcements;
    private final AnnouncementDelivery delivery;
    private final AnnouncementProperties properties;
    private final AuditKey keys;
    private final Object lock = new Object();
    private final Map<String, int[]> clicksToday = new HashMap<>();
    private final Map<String, long[]> anonymous = new HashMap<>();

    public AnnouncementEvents(JdbcTemplate db, PlatformTransactionManager transactions, Announcements announcements, AnnouncementDelivery delivery,
                              AnnouncementProperties properties, AuditKey keys) {
        this.db = db; this.tx = new TransactionTemplate(transactions); this.announcements = announcements; this.delivery = delivery;
        this.properties = properties; this.keys = keys;
    }

    /** Records what applies; everything else is ignored. {@code username} is null for a visitor who is not signed in. */
    public void record(Batch batch, String username, boolean administrator, String address) {
        delivery.requireEnabled();
        if (batch == null || batch.events() == null || batch.events().isEmpty()) return;
        var accepted = new ArrayList<Event>();
        for (Event e : batch.events().stream().limit(MAX_EVENTS).toList()) if (e != null && wellFormed(e) && (username != null || "LOGIN".equals(e.slot()))) accepted.add(e);
        if (accepted.isEmpty()) return;
        if (username == null) {
            int granted = takeAnonymous(address, accepted.size());
            if (granted <= 0) return;
            accepted = new ArrayList<>(accepted.subList(0, granted));
        }
        final var events = accepted;
        String platform = AnnouncementDelivery.platform(batch.platform());
        String version = AnnouncementDelivery.version(batch.webVersion());
        var subject = delivery.subject(username, platform, version == null ? LENIENT_VERSION : version);
        long now = subject.nowMs();
        LocalDate today = LocalDate.now(Announcements.ZONE);
        var snapshot = announcements.snapshot();
        var rows = new HashMap<String, Row>();
        snapshot.rows().forEach(r -> rows.put(r.id(), r));

        synchronized (lock) {
            tx.executeWithoutResult(status -> {
                var receipts = new LinkedHashMap<String, Rc>();
                var deltas = new LinkedHashMap<String, long[]>();
                for (Event e : events) {
                    Row a = rows.get(e.id());
                    var config = snapshot.slots().get(e.slot());
                    if (a == null || config == null || !config.enabled() || a.contentVersion() != e.contentVersion() || a.placement(e.slot()) == null) continue;
                    boolean aimed = "INBOX".equals(e.slot()) ? delivery.listed(a, subject, now) : delivery.reaches(a, subject, now);
                    if (!aimed) continue;
                    boolean counted = !administrator && "PUBLISHED".equals(a.publishState());
                    long[] delta = deltas.computeIfAbsent(a.id() + "|" + a.contentVersion() + "|" + today + "|" + e.slot() + "|" + platform, k -> new long[7]);
                    if (username == null) { anonymousEvent(e.type(), delta, counted); continue; }
                    String key = AnnouncementDelivery.key(a.id(), e.slot(), a.contentVersion());
                    Rc rc = receipts.computeIfAbsent(key, k -> load(a.id(), username, e.slot(), a.contentVersion()));
                    if (rc.counted != counted) { rc.counted = counted; rc.dirty = true; }
                    apply(e.type(), rc, delta, counted, now, today, key);
                    if (!counted) java.util.Arrays.fill(delta, 0);
                }
                receipts.values().stream().filter(r -> r.dirty).forEach(this::save);
                deltas.forEach(this::addStats);
            });
        }
    }

    private void apply(String type, Rc rc, long[] d, boolean counted, long now, LocalDate today, String key) {
        switch (type) {
            case "IMPRESSION" -> {
                if (rc.lastImpression != null && now - rc.lastImpression < IMPRESSION_WINDOW_MS) return;
                boolean firstToday = !today.equals(rc.lastDay);
                rc.impressions++;
                if (rc.firstImpression == null) rc.firstImpression = now;
                rc.lastImpression = now; rc.lastDay = today; rc.dirty = true;
                if (counted) { d[0]++; if (firstToday) d[1]++; }
            }
            case "READ" -> {
                if (rc.readAt != null && day(rc.readAt).equals(today)) return;
                rc.readAt = now; rc.dirty = true;
                if (counted) { d[2]++; d[3]++; }
            }
            case "CLICK" -> {
                int[] used = clicksToday.computeIfAbsent(key + "|" + today, k -> new int[1]);
                if (used[0] >= MAX_CLICKS_PER_DAY) return;
                used[0]++;
                boolean firstToday = rc.clickedAt == null || !day(rc.clickedAt).equals(today);
                rc.clickedAt = now; rc.dirty = true;
                if (counted) { d[4]++; if (firstToday) d[5]++; }
            }
            case "DISMISS" -> {
                if (rc.dismissedAt != null && day(rc.dismissedAt).equals(today)) return;
                rc.dismissedAt = now; rc.dirty = true;
                if (counted) d[6]++;
            }
            default -> { }
        }
    }

    /** A visitor on the login page: counts only, no people (design 5.1). */
    private static void anonymousEvent(String type, long[] d, boolean counted) {
        if (!counted) return;
        switch (type) {
            case "IMPRESSION" -> d[0]++;
            case "READ" -> d[2]++;
            case "CLICK" -> d[4]++;
            case "DISMISS" -> d[6]++;
            default -> { }
        }
    }

    private static boolean wellFormed(Event e) {
        return e.id() != null && e.id().length() == 36 && e.contentVersion() != null && e.contentVersion() > 0
                && e.slot() != null && Announcements.SLOTS.contains(e.slot()) && e.type() != null && TYPES.contains(e.type());
    }

    private static LocalDate day(long ms) { return Instant.ofEpochMilli(ms).atZone(Announcements.ZONE).toLocalDate(); }

    // ---- storage ------------------------------------------------------------------------------------------------------------

    private Rc load(String id, String owner, String slot, int version) {
        var found = db.query("SELECT first_impression_at_ms,last_impression_at_ms,last_impression_day,impressions,read_at_ms,clicked_at_ms,dismissed_at_ms,counted "
                + "FROM announcement_receipt WHERE announcement_id=? AND owner_username=? AND slot_key=? AND content_version=?", (r, i) -> {
            var rc = new Rc();
            rc.firstImpression = nullable(r, 1); rc.lastImpression = nullable(r, 2);
            var d = r.getDate(3); rc.lastDay = d == null ? null : d.toLocalDate();
            rc.impressions = r.getInt(4); rc.readAt = nullable(r, 5); rc.clickedAt = nullable(r, 6); rc.dismissedAt = nullable(r, 7); rc.counted = r.getBoolean(8);
            return rc;
        }, id, owner, slot, version);
        var rc = found.isEmpty() ? new Rc() : found.getFirst();
        rc.id = id; rc.owner = owner; rc.slot = slot; rc.version = version;
        return rc;
    }

    private static Long nullable(java.sql.ResultSet r, int column) throws java.sql.SQLException {
        long value = r.getLong(column);
        return r.wasNull() ? null : value;
    }

    private void save(Rc rc) {
        db.update(SqlDialect.of(db).upsert("announcement_receipt", "announcement_id,owner_username,slot_key,content_version",
                "announcement_id,owner_username,slot_key,content_version,first_impression_at_ms,last_impression_at_ms,last_impression_day,impressions,read_at_ms,clicked_at_ms,dismissed_at_ms,counted"),
                rc.id, rc.owner, rc.slot, rc.version, rc.firstImpression, rc.lastImpression, rc.lastDay == null ? null : Date.valueOf(rc.lastDay), rc.impressions,
                rc.readAt, rc.clickedAt, rc.dismissedAt, rc.counted);
    }

    /** Adds one batch's numbers to the day row (read, add, write back; all under the service lock). */
    private void addStats(String key, long[] d) {
        boolean any = false;
        for (long v : d) any |= v != 0;
        if (!any) return;
        String[] k = key.split("\\|");
        var date = Date.valueOf(LocalDate.parse(k[2]));
        var current = db.query("SELECT impressions,impression_users,reads,read_users,clicks,click_users,dismisses FROM announcement_stat_day "
                + "WHERE announcement_id=? AND content_version=? AND stat_day=? AND slot_key=? AND platform=?", (r, i) -> new long[] {
                r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6), r.getLong(7)}, k[0], Integer.parseInt(k[1]), date, k[3], k[4]);
        long[] sum = current.isEmpty() ? new long[7] : current.getFirst();
        for (int i = 0; i < 7; i++) sum[i] += d[i];
        db.update(SqlDialect.of(db).upsert("announcement_stat_day", "announcement_id,content_version,stat_day,slot_key,platform",
                "announcement_id,content_version,stat_day,slot_key,platform,impressions,impression_users,reads,read_users,clicks,click_users,dismisses"),
                k[0], Integer.parseInt(k[1]), date, k[3], k[4], sum[0], sum[1], sum[2], sum[3], sum[4], sum[5], sum[6]);
    }

    /** Events a visitor's address may still send this hour (design 5.2); keeps only a digest, never the address. */
    private int takeAnonymous(String address, int wanted) {
        String bucket = keys.throttleKey("announcement-addr:" + (address == null ? "" : address));
        long now = announcements.now();
        synchronized (anonymous) {
            if (anonymous.size() > 20_000) anonymous.entrySet().removeIf(e -> now - e.getValue()[0] >= HOUR);
            long[] window = anonymous.get(bucket);
            if (window == null || now - window[0] >= HOUR) { window = new long[] {now, 0}; anonymous.put(bucket, window); }
            int granted = (int) Math.min(wanted, Math.max(0, properties.anonymousEventsHourly() - window[1]));
            window[1] += granted;
            return granted;
        }
    }

    /** Janitor work (design 6): receipts go once their announcement has been over for the retention period; the daily numbers stay. */
    public int sweep(long nowMs) {
        long cutoff = nowMs - properties.receiptRetentionDays() * Announcements.DAY;
        int removed = db.update("DELETE FROM announcement_receipt WHERE announcement_id IN (SELECT id FROM announcement WHERE ends_at_ms<? "
                + "OR (publish_state='WITHDRAWN' AND updated_at_ms<?))", cutoff, cutoff);
        String today = LocalDate.now(Announcements.ZONE).toString();
        synchronized (lock) { clicksToday.keySet().removeIf(k -> !k.endsWith("|" + today)); }
        synchronized (anonymous) { anonymous.entrySet().removeIf(e -> nowMs - e.getValue()[0] >= HOUR); }
        return removed;
    }
}
