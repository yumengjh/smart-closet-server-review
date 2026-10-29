package com.smartcloset.security;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Deterministic daily upkeep of the audit tables this feature owns ({@code account_event}, {@code management_operation_log}):
 * seal the completed days ({@link AuditDigest}), then delete rows older than the retention period, always at a business-day
 * boundary so a sealed day is never half deleted. Runs 2 minutes after start (catch-up) and at 00:10 every day;
 * {@code closet.audit.retention-days} (default 180, at least 30). Business tables that the audit view only reads
 * (model_usage, generation_attempt, agent_command) keep their own lifecycle.
 */
@Component
public class SecurityAuditRetention {
    private static final Logger log = LoggerFactory.getLogger(SecurityAuditRetention.class);
    public static final int DEFAULT_DAYS = 180, MIN_DAYS = 30;
    private final JdbcTemplate jdbc;
    private final AccountEvents events;
    private final AuditDigest digests;
    private final int retentionDays;
    private ScheduledExecutorService janitor;

    public SecurityAuditRetention(JdbcTemplate jdbc, AccountEvents events, AuditDigest digests, @Value("${closet.audit.retention-days:180}") int retentionDays) {
        if (retentionDays < MIN_DAYS) throw new IllegalArgumentException("closet.audit.retention-days 至少为 " + MIN_DAYS + " 天。");
        this.jdbc = jdbc; this.events = events; this.digests = digests; this.retentionDays = retentionDays;
    }

    public int retentionDays() { return retentionDays; }

    @PostConstruct void start() {
        janitor = Executors.newSingleThreadScheduledExecutor(r -> { var t = new Thread(r, "security-audit-janitor"); t.setDaemon(true); return t; });
        janitor.schedule(this::runSafely, 2, TimeUnit.MINUTES);
        var now = ZonedDateTime.now(QuotaPolicy.ZONE);
        var next = now.toLocalDate().atStartOfDay(QuotaPolicy.ZONE).plusMinutes(10);
        if (!next.isAfter(now)) next = next.plusDays(1);
        janitor.scheduleAtFixedRate(this::runSafely, java.time.Duration.between(now, next).toMinutes() + 1, 24 * 60, TimeUnit.MINUTES);
    }
    @PreDestroy void stop() { if (janitor != null) janitor.shutdownNow(); }

    private void runSafely() {
        try { run(System.currentTimeMillis()); } catch (RuntimeException e) { log.warn("security audit upkeep failed: {}", e.getClass().getSimpleName()); }
    }

    /** Seals completed days, then purges; returns the number of rows removed. */
    public int run(long nowMs) {
        digests.seal(java.time.Instant.ofEpochMilli(nowMs).atZone(QuotaPolicy.ZONE).toLocalDate());
        return purge(nowMs);
    }

    /** Deletes rows from before the first kept business day as of {@code nowMs}; returns how many were removed. */
    public int purge(long nowMs) {
        LocalDate today = java.time.Instant.ofEpochMilli(nowMs).atZone(QuotaPolicy.ZONE).toLocalDate();
        long cutoff = AuditDigest.firstKeptDay(today, retentionDays).atStartOfDay(QuotaPolicy.ZONE).toInstant().toEpochMilli();
        int removed = events.deleteBefore(cutoff) + jdbc.update("DELETE FROM management_operation_log WHERE occurred_at_ms<?", cutoff);
        if (removed > 0) log.info("security audit purge removed={} retentionDays={}", removed, retentionDays);
        return removed;
    }
}
