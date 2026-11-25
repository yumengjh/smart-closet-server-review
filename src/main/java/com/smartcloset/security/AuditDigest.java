package com.smartcloset.security;

import com.smartcloset.persistence.SqlDialect;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Tamper evidence for the audit tables (design docs/design/2026-10-29-安全审计视图设计.md 防篡改一节). Every completed business day
 * is sealed once: SHA-256 over the day's {@code account_event} and {@code management_operation_log} rows in a fixed form, then a
 * chain digest over (previous day's digest, day, row count, rows hash). {@link #verify()} recomputes whatever is still stored and
 * names the first day that no longer matches. Without a copy kept elsewhere this detects careless edits and deletions, not someone
 * who rewrites the whole chain; each sealed digest is therefore also written to the application log.
 */
@Service
public class AuditDigest {
    private static final Logger log = LoggerFactory.getLogger(AuditDigest.class);
    static final String GENESIS = "0".repeat(64);
    public record Problem(LocalDate day, String kind, String message) {}
    public record Report(String status, int sealedDays, int verifiedDays, int expiredDays, int unsealedDays, LocalDate latestDay, String latestDigest, List<Problem> problems) {}
    private record Sealed(LocalDate day, long count, String rows, String prev, String digest) {}

    private final JdbcTemplate jdbc;
    private final int retentionDays;
    public AuditDigest(JdbcTemplate jdbc, @Value("${closet.audit.retention-days:180}") int retentionDays) { this.jdbc = jdbc; this.retentionDays = retentionDays; }

    private static long startOf(LocalDate day) { return day.atStartOfDay(QuotaPolicy.ZONE).toInstant().toEpochMilli(); }

    /** First business day whose rows retention keeps; earlier days only exist as digests. */
    public static LocalDate firstKeptDay(LocalDate today, int retentionDays) { return today.minusDays(retentionDays); }

    /** Seals every completed day (before {@code today}) that has no digest yet and returns how many were written. */
    public int seal(LocalDate today) {
        LocalDate last = jdbc.query("SELECT MAX(digest_day) FROM audit_digest", rs -> rs.next() && rs.getDate(1) != null ? rs.getDate(1).toLocalDate() : null);
        LocalDate from;
        String prev = GENESIS;
        if (last != null) {
            from = last.plusDays(1);
            prev = jdbc.queryForObject("SELECT sha256 FROM audit_digest WHERE digest_day=?", String.class, java.sql.Date.valueOf(last));
        } else {
            Long first = jdbc.queryForObject("SELECT MIN(t) FROM (SELECT MIN(occurred_at_ms) t FROM account_event UNION ALL SELECT MIN(occurred_at_ms) FROM management_operation_log) u", Long.class);
            if (first == null) return 0;
            from = java.time.Instant.ofEpochMilli(first).atZone(QuotaPolicy.ZONE).toLocalDate();
        }
        int written = 0;
        for (LocalDate day = from; day.isBefore(today); day = day.plusDays(1)) {
            var rows = rowsHash(day);
            String digest = chain(prev, day, rows.count(), rows.hash());
            try {
                SqlDialect.of(jdbc).guardedUpdate(jdbc, "INSERT INTO audit_digest(digest_day,event_count,rows_sha256,prev_sha256,sha256,sealed_at_ms) VALUES(?,?,?,?,?,?)",
                        java.sql.Date.valueOf(day), rows.count(), rows.hash(), prev, digest, System.currentTimeMillis());
            } catch (DuplicateKeyException e) { return written; }
            if (rows.count() > 0) log.info("audit digest day={} events={} sha256={}", day, rows.count(), digest);
            prev = digest; written++;
        }
        return written;
    }

    /** Recomputes the stored chain and, for days whose rows are still kept, the rows themselves. */
    public Report verify(LocalDate today) {
        var sealed = jdbc.query("SELECT digest_day,event_count,rows_sha256,prev_sha256,sha256 FROM audit_digest ORDER BY digest_day",
                (r, n) -> new Sealed(r.getDate(1).toLocalDate(), r.getLong(2), r.getString(3), r.getString(4), r.getString(5)));
        var problems = new ArrayList<Problem>();
        LocalDate firstKept = firstKeptDay(today, retentionDays);
        String prev = GENESIS;
        boolean first = true;
        int verified = 0, expired = 0;
        for (var s : sealed) {
            // The oldest digests may follow days that were never sealed; only a digest that skips an existing one is a break.
            if (!first && !s.prev().equals(prev)) problems.add(new Problem(s.day(), "CHAIN_BROKEN", s.day() + " 的摘要与前一天对不上，之前的摘要被删除或改动。"));
            if (!chain(s.prev(), s.day(), s.count(), s.rows()).equals(s.digest())) problems.add(new Problem(s.day(), "DIGEST_ALTERED", s.day() + " 的摘要记录本身被改动。"));
            if (s.day().isBefore(firstKept)) expired++;
            else {
                var now = rowsHash(s.day());
                if (now.count() != s.count() || !now.hash().equals(s.rows()))
                    problems.add(new Problem(s.day(), "ROWS_MODIFIED", s.day() + " 的审计记录与封存时不一致（封存 " + s.count() + " 条，现有 " + now.count() + " 条）。"));
                verified++;
            }
            prev = s.digest(); first = false;
        }
        LocalDate lastSealed = sealed.isEmpty() ? null : sealed.getLast().day();
        int unsealed = lastSealed == null ? 0 : (int) Math.max(0, java.time.temporal.ChronoUnit.DAYS.between(lastSealed.plusDays(1), today));
        String status = !problems.isEmpty() ? "TAMPERED" : sealed.isEmpty() ? "EMPTY" : "INTACT";
        return new Report(status, sealed.size(), verified, expired, unsealed, lastSealed, sealed.isEmpty() ? null : sealed.getLast().digest(), problems.size() > 50 ? problems.subList(0, 50) : problems);
    }

    private record Rows(long count, String hash) {}
    private Rows rowsHash(LocalDate day) {
        long from = startOf(day), to = startOf(day.plusDays(1));
        MessageDigest sha = sha256();
        long[] count = {0};
        jdbc.query("SELECT id,occurred_at_ms,username,actor,action,detail FROM account_event WHERE occurred_at_ms>=? AND occurred_at_ms<? ORDER BY occurred_at_ms, id",
                rs -> { feed(sha, "A", rs.getString(1), Long.toString(rs.getLong(2)), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)); count[0]++; }, from, to);
        jdbc.query("SELECT id,occurred_at_ms,key_id,operator,request_id,action,target_username,result,detail FROM management_operation_log WHERE occurred_at_ms>=? AND occurred_at_ms<? ORDER BY occurred_at_ms, id",
                rs -> { feed(sha, "M", rs.getString(1), Long.toString(rs.getLong(2)), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9)); count[0]++; }, from, to);
        return new Rows(count[0], HexFormat.of().formatHex(sha.digest()));
    }

    /** Length-prefixed fields, so no value can run into the next one. */
    private static void feed(MessageDigest sha, String tag, String... fields) {
        sha.update(tag.getBytes(StandardCharsets.UTF_8));
        for (String f : fields) {
            byte[] b = f == null ? null : f.getBytes(StandardCharsets.UTF_8);
            sha.update((b == null ? "-1:" : b.length + ":").getBytes(StandardCharsets.UTF_8));
            if (b != null) sha.update(b);
        }
        sha.update((byte) '\n');
    }

    static String chain(String prev, LocalDate day, long count, String rows) {
        return HexFormat.of().formatHex(sha256().digest((prev + "|" + day + "|" + count + "|" + rows).getBytes(StandardCharsets.UTF_8)));
    }
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
