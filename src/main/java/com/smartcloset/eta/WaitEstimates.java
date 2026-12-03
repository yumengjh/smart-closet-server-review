package com.smartcloset.eta;

import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Wait estimates (design 2026-12-03 等待时间预估 §3): timing samples, the administrator's manual or computed values,
 * and what the app shows. Samples carry no account, garment, prompt, image, model or vendor. Computing happens only
 * when an administrator asks ({@link #recompute}); reading never aggregates samples.
 */
@Service
public class WaitEstimates {
    private static final Logger log = LoggerFactory.getLogger(WaitEstimates.class);
    static final Duration WINDOW = Duration.ofDays(14), RETENTION = Duration.ofDays(90);
    static final int MIN_SAMPLES = 5, MAX_REPORTED_MS = 600_000, REPORTS_PER_MINUTE = 10;
    public static final int MIN_MANUAL = 3, MAX_MANUAL = 1800;

    public enum Mode { COMPUTED, MANUAL }
    public enum Outcome { OK, FAILED, CANCELLED }

    /** What the app shows: seconds to count down, and when a wait counts as slow. */
    public record Estimate(String kind, String tier, int seconds, int slowSeconds) {}
    /** One kind × tier for the management page. */
    public record Setting(String kind, String tier, String mode, int effectiveSeconds, int defaultSeconds, Integer manualSeconds,
                          Integer computedSeconds, Integer computedP80Seconds, Integer sampleCount, Long computedAtMs,
                          int recentSamples, int recentFailures) {}
    /** Result of one recompute: {@code insufficient} keeps the previous computed value. */
    public record Computed(String kind, String tier, int samples, Integer seconds, Integer p80Seconds, boolean insufficient) {}

    private final JdbcTemplate db;
    private final Clock clock;
    private final Map<String, int[]> reports = new ConcurrentHashMap<>();
    private ScheduledExecutorService janitor;

    @Autowired
    public WaitEstimates(JdbcTemplate db) { this(db, Clock.systemUTC()); }
    WaitEstimates(JdbcTemplate db, Clock clock) { this.db = db; this.clock = clock; }

    @jakarta.annotation.PostConstruct void start() {
        janitor = Executors.newSingleThreadScheduledExecutor(r -> { var t = new Thread(r, "wait-estimate-janitor"); t.setDaemon(true); return t; });
        janitor.scheduleWithFixedDelay(() -> {
            try { purge(); reports.clear(); } catch (RuntimeException e) { log.warn("timing sample purge deferred: {}", e.getClass().getSimpleName()); }
        }, 10, 24 * 60, TimeUnit.MINUTES);
    }
    @PreDestroy void stop() { if (janitor != null) janitor.shutdownNow(); }

    /** Server-side sample (a render that just succeeded); call inside the caller's transaction or alone. */
    public void record(WaitKind kind, String tier, Outcome outcome, long durationMs) {
        if (durationMs < 0) return;
        db.update("INSERT INTO timing_sample(kind,tier,outcome,duration_ms,created_at_ms) VALUES(?,?,?,?,?)",
                kind.name(), WaitKind.tier(tier) ? tier : WaitKind.STANDARD, outcome.name(), (int) Math.min(durationMs, Integer.MAX_VALUE), clock.millis());
    }

    /**
     * A browser-measured sample. Returns false (and stores nothing) when the account already reported
     * {@value #REPORTS_PER_MINUTE} this minute; the caller still answers 204 so try-on never notices.
     */
    public boolean report(String owner, WaitKind kind, String tier, Outcome outcome, int durationMs) {
        if (!kind.reportable()) throw new IllegalArgumentException("kind");
        if (!WaitKind.tier(tier) || durationMs < 0 || durationMs > MAX_REPORTED_MS) throw new IllegalArgumentException("value");
        long minute = clock.millis() / 60_000;
        int[] slot = reports.compute(owner, (k, v) -> v == null || v[0] != (int) minute ? new int[] {(int) minute, 1} : new int[] {v[0], v[1] + 1});
        if (slot[1] > REPORTS_PER_MINUTE) return false;
        record(kind, tier, outcome, durationMs);
        return true;
    }

    /** Every kind × tier the app may ask about, from settings only (no aggregation). */
    public List<Estimate> estimates() {
        var stored = stored();
        var result = new ArrayList<Estimate>();
        for (WaitKind kind : WaitKind.values()) for (String tier : List.of(WaitKind.STANDARD, WaitKind.PREMIUM)) {
            var row = stored.get(key(kind.name(), tier));
            int seconds = effective(kind, tier, row);
            int slow = row != null && Mode.COMPUTED.name().equals(row.mode) && row.computed != null && row.p80 != null
                    ? Math.max(row.p80, seconds) : (int) Math.ceil(seconds * 1.5);
            result.add(new Estimate(kind.name(), tier, seconds, slow));
        }
        return result;
    }

    public List<Setting> settings() {
        var stored = stored();
        long since = clock.millis() - WINDOW.toMillis();
        var counts = new ConcurrentHashMap<String, int[]>();
        db.query("SELECT kind,tier,outcome,COUNT(*) FROM timing_sample WHERE created_at_ms>=? GROUP BY kind,tier,outcome", rs -> {
            int[] c = counts.computeIfAbsent(key(rs.getString(1), rs.getString(2)), k -> new int[2]);
            int n = rs.getInt(4);
            c[0] += n; if (Outcome.FAILED.name().equals(rs.getString(3))) c[1] += n;
        }, since);
        var result = new ArrayList<Setting>();
        for (WaitKind kind : WaitKind.values()) for (String tier : List.of(WaitKind.STANDARD, WaitKind.PREMIUM)) {
            var row = stored.get(key(kind.name(), tier));
            int[] c = counts.getOrDefault(key(kind.name(), tier), new int[2]);
            result.add(new Setting(kind.name(), tier, row == null ? Mode.COMPUTED.name() : row.mode, effective(kind, tier, row), kind.defaultSeconds(tier),
                    row == null ? null : row.manual, row == null ? null : row.computed, row == null ? null : row.p80,
                    row == null ? null : row.samples, row == null ? null : row.computedAt, c[0], c[1]));
        }
        return result;
    }

    /** Administrator choice: MANUAL with seconds, or back to COMPUTED (the manual value is kept for later). */
    public Setting update(WaitKind kind, String tier, Mode mode, Integer manualSeconds) {
        if (!WaitKind.tier(tier)) throw new IllegalArgumentException("tier");
        if (mode == Mode.MANUAL && (manualSeconds == null || manualSeconds < MIN_MANUAL || manualSeconds > MAX_MANUAL)) throw new IllegalArgumentException("manualSeconds");
        if (manualSeconds != null && (manualSeconds < MIN_MANUAL || manualSeconds > MAX_MANUAL)) throw new IllegalArgumentException("manualSeconds");
        long now = clock.millis();
        int changed = manualSeconds == null
                ? db.update("UPDATE eta_setting SET mode=?,updated_at_ms=? WHERE kind=? AND tier=?", mode.name(), now, kind.name(), tier)
                : db.update("UPDATE eta_setting SET mode=?,manual_seconds=?,updated_at_ms=? WHERE kind=? AND tier=?", mode.name(), manualSeconds, now, kind.name(), tier);
        if (changed == 0) db.update("INSERT INTO eta_setting(kind,tier,mode,manual_seconds,updated_at_ms) VALUES(?,?,?,?,?)", kind.name(), tier, mode.name(), manualSeconds, now);
        return settings().stream().filter(s -> s.kind().equals(kind.name()) && s.tier().equals(tier)).findFirst().orElseThrow();
    }

    /**
     * Median and P80 of the last 14 days of successful samples, after dropping the top and bottom 5%. Fewer than
     * {@value #MIN_SAMPLES} samples keep the previous result. {@code kind}/{@code tier} null means all.
     */
    public List<Computed> recompute(WaitKind only, String onlyTier) {
        long now = clock.millis(), since = now - WINDOW.toMillis();
        var result = new ArrayList<Computed>();
        for (WaitKind kind : WaitKind.values()) {
            if (only != null && only != kind) continue;
            for (String tier : List.of(WaitKind.STANDARD, WaitKind.PREMIUM)) {
                if (onlyTier != null && !onlyTier.equals(tier)) continue;
                var values = db.queryForList("SELECT duration_ms FROM timing_sample WHERE kind=? AND tier=? AND outcome='OK' AND created_at_ms>=? ORDER BY duration_ms",
                        Integer.class, kind.name(), tier, since);
                if (values.size() < MIN_SAMPLES) { result.add(new Computed(kind.name(), tier, values.size(), null, null, true)); continue; }
                int cut = (int) Math.floor(values.size() * 0.05);
                var kept = values.subList(cut, values.size() - cut);
                int median = seconds(percentile(kept, 0.5)), p80 = seconds(percentile(kept, 0.8));
                int changed = db.update("UPDATE eta_setting SET computed_seconds=?,computed_p80_seconds=?,sample_count=?,computed_at_ms=?,updated_at_ms=? WHERE kind=? AND tier=?",
                        median, p80, values.size(), now, now, kind.name(), tier);
                if (changed == 0) db.update("INSERT INTO eta_setting(kind,tier,mode,computed_seconds,computed_p80_seconds,sample_count,computed_at_ms,updated_at_ms) VALUES(?,?,?,?,?,?,?,?)",
                        kind.name(), tier, Mode.COMPUTED.name(), median, p80, values.size(), now, now);
                result.add(new Computed(kind.name(), tier, values.size(), median, p80, false));
            }
        }
        return result;
    }

    /** Drops samples older than 90 days. */
    public int purge() { return db.update("DELETE FROM timing_sample WHERE created_at_ms<?", clock.millis() - RETENTION.toMillis()); }

    static double percentile(List<Integer> sorted, double p) {
        if (sorted.size() == 1) return sorted.getFirst();
        double rank = p * (sorted.size() - 1);
        int low = (int) Math.floor(rank), high = (int) Math.ceil(rank);
        return sorted.get(low) + (sorted.get(high) - sorted.get(low)) * (rank - low);
    }
    private static int seconds(double ms) { return Math.max(1, (int) Math.round(ms / 1000.0)); }

    private record Row(String mode, Integer manual, Integer computed, Integer p80, Integer samples, Long computedAt) {}
    private static String key(String kind, String tier) { return kind + "|" + tier; }

    private int effective(WaitKind kind, String tier, Row row) {
        if (row != null && Mode.MANUAL.name().equals(row.mode) && row.manual != null) return row.manual;
        if (row != null && row.computed != null) return row.computed;
        return kind.defaultSeconds(tier);
    }

    private Map<String, Row> stored() {
        var map = new java.util.HashMap<String, Row>();
        db.query("SELECT kind,tier,mode,manual_seconds,computed_seconds,computed_p80_seconds,sample_count,computed_at_ms FROM eta_setting", rs -> {
            map.put(key(rs.getString(1), rs.getString(2)), new Row(rs.getString(3), (Integer) rs.getObject(4), (Integer) rs.getObject(5),
                    (Integer) rs.getObject(6), (Integer) rs.getObject(7), rs.getObject(8) == null ? null : rs.getLong(8)));
        });
        return map;
    }
}
