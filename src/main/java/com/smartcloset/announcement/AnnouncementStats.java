package com.smartcloset.announcement;

import com.smartcloset.announcement.Announcements.QuickStats;
import com.smartcloset.image.ProcessingException;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Numbers for the management platform (design 5.4). Head counts come from the receipts (one account counted once, counted rows only),
 * the daily, per slot and per platform figures from {@code announcement_stat_day}. Nothing here names a user.
 */
@Service
public class AnnouncementStats {
    static final int MAX_RANGE_DAYS = 366;

    public record Totals(long impressions, long impressionUsers, long reads, long readUsers, long clicks, long clickUsers, long dismisses, long dismissUsers,
                         Double readRate, Double clickRate, Double dismissRate, long anonymousImpressions, long anonymousClicks) {}
    public record Daily(String day, long impressions, long reads, long clicks, long dismisses) {}
    public record SlotStat(String slot, long impressions, long impressionUsers, long reads, long clicks, long dismisses, Double clickRate) {}
    public record PlatformStat(String platform, long impressions) {}
    public record View(int contentVersion, List<Integer> versions, Totals totals, List<Daily> daily, List<SlotStat> slots, List<PlatformStat> platforms) {}

    private final JdbcTemplate db;

    public AnnouncementStats(JdbcTemplate db) { this.db = db; }

    /** Headline numbers of each row's current content version, by announcement id. */
    Map<String, QuickStats> quick(List<Announcements.Row> rows) {
        var out = new LinkedHashMap<String, QuickStats>();
        if (rows.isEmpty()) return out;
        var current = new LinkedHashMap<String, Integer>();
        rows.forEach(r -> current.put(r.id(), r.contentVersion()));
        String marks = String.join(",", java.util.Collections.nCopies(rows.size(), "?"));
        db.query("SELECT announcement_id,content_version," + USERS + " FROM announcement_receipt WHERE counted=TRUE AND announcement_id IN (" + marks + ") "
                + "GROUP BY announcement_id,content_version", rs -> {
            String id = rs.getString(1);
            if (rs.getInt(2) != current.get(id)) return;
            long impression = rs.getLong(3), read = rs.getLong(4), click = rs.getLong(5);
            out.put(id, new QuickStats(impression, read, click, rate(read, impression), rate(click, impression)));
        }, rows.stream().map(Announcements.Row::id).toArray());
        return out;
    }

    private static final String USERS = "COUNT(DISTINCT CASE WHEN first_impression_at_ms IS NOT NULL THEN owner_username END),"
            + "COUNT(DISTINCT CASE WHEN read_at_ms IS NOT NULL THEN owner_username END),"
            + "COUNT(DISTINCT CASE WHEN clicked_at_ms IS NOT NULL THEN owner_username END),"
            + "COUNT(DISTINCT CASE WHEN dismissed_at_ms IS NOT NULL THEN owner_username END)";

    /** Rates are shares of the people who saw it; a person can read from the list without a counted impression, so they stop at 1. */
    static Double rate(long part, long whole) { return whole <= 0 ? null : Math.min(1.0, (double) part / whole); }

    public View stats(String id, Integer contentVersion, LocalDate from, LocalDate to) {
        var head = db.query("SELECT starts_at_ms,content_version FROM announcement WHERE id=?", (r, i) -> new long[] {r.getLong(1), r.getLong(2)}, id);
        if (head.isEmpty()) throw Announcements.missing();
        int current = (int) head.getFirst()[1];
        int version = contentVersion == null ? current : contentVersion;
        if (version < 1) throw Announcements.invalid("contentVersion 须为正整数。");
        LocalDate today = LocalDate.now(Announcements.ZONE);
        LocalDate start = from != null ? from : Instant.ofEpochMilli(head.getFirst()[0]).atZone(Announcements.ZONE).toLocalDate();
        LocalDate end = to != null ? to : today;
        if (to == null && end.isBefore(start)) end = start;
        if (end.isBefore(start)) throw Announcements.invalid("from 不能晚于 to。");
        if (end.toEpochDay() - start.toEpochDay() >= MAX_RANGE_DAYS) throw Announcements.invalid("日期范围最长 " + MAX_RANGE_DAYS + " 天。");

        var versions = new TreeSet<Integer>(db.queryForList("SELECT DISTINCT content_version FROM announcement_stat_day WHERE announcement_id=?", Integer.class, id));
        versions.add(current);

        long[] t = db.query("SELECT COALESCE(SUM(impressions),0),COALESCE(SUM(reads),0),COALESCE(SUM(clicks),0),COALESCE(SUM(dismisses),0),"
                + "COALESCE(SUM(CASE WHEN slot_key='LOGIN' THEN impressions ELSE 0 END),0),COALESCE(SUM(CASE WHEN slot_key='LOGIN' THEN clicks ELSE 0 END),0) "
                + "FROM announcement_stat_day WHERE announcement_id=? AND content_version=? AND stat_day>=? AND stat_day<=?",
                (r, i) -> new long[] {r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6)},
                id, version, Date.valueOf(start), Date.valueOf(end)).getFirst();
        long[] u = db.query("SELECT " + USERS + " FROM announcement_receipt WHERE counted=TRUE AND announcement_id=? AND content_version=?",
                (r, i) -> new long[] {r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4)}, id, version).getFirst();
        var totals = new Totals(t[0], u[0], t[1], u[1], t[2], u[2], t[3], u[3], rate(u[1], u[0]), rate(u[2], u[0]), rate(u[3], u[0]), t[4], t[5]);

        var days = new LinkedHashMap<LocalDate, long[]>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) days.put(d, new long[4]);
        db.query("SELECT stat_day,SUM(impressions),SUM(reads),SUM(clicks),SUM(dismisses) FROM announcement_stat_day WHERE announcement_id=? AND content_version=? "
                + "AND stat_day>=? AND stat_day<=? GROUP BY stat_day", rs -> {
            var row = days.get(rs.getDate(1).toLocalDate());
            if (row != null) { row[0] = rs.getLong(2); row[1] = rs.getLong(3); row[2] = rs.getLong(4); row[3] = rs.getLong(5); }
        }, id, version, Date.valueOf(start), Date.valueOf(end));
        var daily = new ArrayList<Daily>();
        days.forEach((d, v) -> daily.add(new Daily(d.toString(), v[0], v[1], v[2], v[3])));

        var slots = new ArrayList<SlotStat>();
        db.query("SELECT slot_key,SUM(impressions),SUM(impression_users),SUM(reads),SUM(clicks),SUM(click_users),SUM(dismisses) FROM announcement_stat_day "
                + "WHERE announcement_id=? AND content_version=? AND stat_day>=? AND stat_day<=? GROUP BY slot_key", rs -> {
            long users = rs.getLong(3);
            slots.add(new SlotStat(rs.getString(1), rs.getLong(2), users, rs.getLong(4), rs.getLong(5), rs.getLong(7), rate(rs.getLong(6), users)));
        }, id, version, Date.valueOf(start), Date.valueOf(end));
        slots.sort(java.util.Comparator.comparingInt(s -> Announcements.SLOTS.indexOf(s.slot())));

        var platforms = db.query("SELECT platform,SUM(impressions) FROM announcement_stat_day WHERE announcement_id=? AND content_version=? AND stat_day>=? AND stat_day<=? "
                + "GROUP BY platform ORDER BY SUM(impressions) DESC, platform", (r, i) -> new PlatformStat(r.getString(1), r.getLong(2)),
                id, version, Date.valueOf(start), Date.valueOf(end));
        return new View(version, List.copyOf(versions), totals, daily, slots, platforms);
    }
}
