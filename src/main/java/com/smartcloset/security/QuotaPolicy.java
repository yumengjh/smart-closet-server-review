package com.smartcloset.security;

import com.smartcloset.persistence.SqlDialect;
import com.smartcloset.agent.AgentProperties;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Single source of per-account daily limits; per-user overrides live in closet_user_quota. */
@Component
public class QuotaPolicy {
    public static final int DEFAULT_IMAGE_DAILY_LIMIT = 60; // quota units (设计 上游多路冗余 第九节): 标准一张 1，高质量一张 3
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    public record Item(int limit, int used, boolean overridden) {}
    public record Snapshot(Item image, Item agent, long resetAtMs) {}
    public record Overrides(Integer imageDailyLimit, Integer agentDailyLimit) {}

    private final JdbcTemplate jdbc;
    private final AgentProperties agent;
    private final int newAccountHours, newAccountImageLimit, newAccountAgentLimit;
    /** Issue #221: plan entitlements; absent (tests) or switched off means every limit is exactly as before. */
    private com.smartcloset.billing.EntitlementService entitlements;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEntitlements(com.smartcloset.billing.EntitlementService entitlements) { this.entitlements = entitlements; }
    public QuotaPolicy(JdbcTemplate jdbc, AgentProperties agent) { this(jdbc, agent, 0, 0, 0); }
    /**
     * New-account limits (issue #129): for {@code newAccountHours} after a self registration (OPEN or INVITE) the default
     * daily limits are lowered to the new-account values (never raised). An administrator's per-user override still wins.
     * {@code newAccountHours} of 0 or less turns this off and the defaults apply exactly as before.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public QuotaPolicy(JdbcTemplate jdbc, AgentProperties agent,
            @org.springframework.beans.factory.annotation.Value("${closet.account.new-account.hours:0}") int newAccountHours,
            @org.springframework.beans.factory.annotation.Value("${closet.account.new-account.image-daily-limit:15}") int newAccountImageLimit,
            @org.springframework.beans.factory.annotation.Value("${closet.account.new-account.agent-daily-limit:10}") int newAccountAgentLimit) {
        this.jdbc = jdbc; this.agent = agent; this.newAccountHours = newAccountHours;
        this.newAccountImageLimit = Math.max(0, newAccountImageLimit); this.newAccountAgentLimit = Math.max(0, newAccountAgentLimit);
    }

    public static LocalDate today() { return LocalDate.now(ZONE); }
    public int imageDailyLimit(String owner) { var o = overrides(owner).imageDailyLimit(); return o == null ? defaultImageLimit(owner) : o; }
    public int agentDailyLimit(String owner) { var o = overrides(owner).agentDailyLimit(); return o == null ? defaultAgentLimit(owner) : o; }

    /** Order: administrator override (caller) > active entitlement (only raises) > new-account lowering > default. */
    private int defaultImageLimit(String owner) {
        int base = isNewAccount(owner) ? Math.min(DEFAULT_IMAGE_DAILY_LIMIT, newAccountImageLimit) : DEFAULT_IMAGE_DAILY_LIMIT;
        var lift = entitlements == null ? null : entitlements.lift(owner).imageDailyLimit();
        return lift == null ? base : Math.max(base, lift);
    }
    private int defaultAgentLimit(String owner) {
        int base = isNewAccount(owner) ? Math.min(agent.dailyLimit(), newAccountAgentLimit) : agent.dailyLimit();
        var lift = entitlements == null ? null : entitlements.lift(owner).agentDailyLimit();
        return lift == null ? base : Math.max(base, lift);
    }

    /** True while a self-registered account is younger than the configured hours; read from closet_user so a restart changes nothing. */
    public boolean isNewAccount(String owner) {
        if (newAccountHours <= 0 || owner == null) return false;
        Integer young = jdbc.queryForObject("SELECT COUNT(*) FROM closet_user WHERE username=? AND registered_via IN ('OPEN','INVITE') AND created_at_ms>?",
                Integer.class, owner, System.currentTimeMillis() - newAccountHours * 3_600_000L);
        return young != null && young > 0;
    }

    public Overrides overrides(String owner) {
        if (owner == null) return new Overrides(null, null);
        var rows = jdbc.query("SELECT image_daily_limit,agent_daily_limit FROM closet_user_quota WHERE owner_username=?",
                (r, n) -> new Overrides((Integer) r.getObject(1), (Integer) r.getObject(2)), owner);
        return rows.isEmpty() ? new Overrides(null, null) : rows.getFirst();
    }

    @Transactional
    public void setOverrides(String owner, Overrides overrides) {
        for (Integer value : new Integer[]{overrides.imageDailyLimit(), overrides.agentDailyLimit()})
            if (value != null && (value < 0 || value > 1000)) throw new IllegalArgumentException("额度需在 0 到 1000 之间。");
        // Upsert only the two message limits: the row may also carry the assistant token-budget override, which this call must not touch.
        jdbc.update(SqlDialect.of(jdbc).upsert("closet_user_quota", "owner_username", "owner_username,image_daily_limit,agent_daily_limit,updated_at_ms"),
                owner, overrides.imageDailyLimit(), overrides.agentDailyLimit(), System.currentTimeMillis());
        jdbc.update("DELETE FROM closet_user_quota WHERE owner_username=? AND image_daily_limit IS NULL AND agent_daily_limit IS NULL AND agent_token_daily_limit IS NULL", owner);
    }

    public Snapshot snapshot(String owner) {
        var day = java.sql.Date.valueOf(today());
        var o = overrides(owner);
        int image = used("ai_daily_quota", owner, day), messages = used("agent_daily_quota", owner, day);
        return new Snapshot(new Item(o.imageDailyLimit() == null ? defaultImageLimit(owner) : o.imageDailyLimit(), image, o.imageDailyLimit() != null),
                new Item(o.agentDailyLimit() == null ? defaultAgentLimit(owner) : o.agentDailyLimit(), messages, o.agentDailyLimit() != null),
                today().plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli());
    }

    private int used(String table, String owner, java.sql.Date day) {
        var rows = jdbc.query("SELECT used FROM " + table + " WHERE owner_username=? AND quota_date=?", (r, n) -> r.getInt(1), owner, day);
        return rows.isEmpty() ? 0 : rows.getFirst();
    }
}
