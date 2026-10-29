package com.smartcloset.security;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Deterministic retention for the audit tables this feature owns ({@code account_event}, {@code management_operation_log}).
 * Runs once shortly after start and then daily; {@code closet.audit.retention-days} (default 180, at least 30). Business tables
 * that the audit view only reads (model_usage, generation_attempt, agent_command) keep their own lifecycle.
 */
@Component
public class SecurityAuditRetention {
    private static final Logger log = LoggerFactory.getLogger(SecurityAuditRetention.class);
    public static final int DEFAULT_DAYS = 180, MIN_DAYS = 30;
    private final JdbcTemplate jdbc;
    private final AccountEvents events;
    private final int retentionDays;
    private ScheduledExecutorService janitor;

    public SecurityAuditRetention(JdbcTemplate jdbc, AccountEvents events, @Value("${closet.audit.retention-days:180}") int retentionDays) {
        if (retentionDays < MIN_DAYS) throw new IllegalArgumentException("closet.audit.retention-days 至少为 " + MIN_DAYS + " 天。");
        this.jdbc = jdbc; this.events = events; this.retentionDays = retentionDays;
    }

    public int retentionDays() { return retentionDays; }

    @PostConstruct void start() {
        janitor = Executors.newSingleThreadScheduledExecutor(r -> { var t = new Thread(r, "security-audit-janitor"); t.setDaemon(true); return t; });
        janitor.scheduleWithFixedDelay(() -> {
            try { purge(System.currentTimeMillis()); } catch (RuntimeException e) { log.warn("security audit purge failed: {}", e.getClass().getSimpleName()); }
        }, 2, 24 * 60, TimeUnit.MINUTES);
    }
    @PreDestroy void stop() { if (janitor != null) janitor.shutdownNow(); }

    /** Deletes rows older than the retention period as of {@code nowMs}; returns how many were removed. */
    public int purge(long nowMs) {
        long cutoff = nowMs - retentionDays * 86_400_000L;
        int removed = events.deleteBefore(cutoff) + jdbc.update("DELETE FROM management_operation_log WHERE occurred_at_ms<?", cutoff);
        if (removed > 0) log.info("security audit purge removed={} retentionDays={}", removed, retentionDays);
        return removed;
    }
}
