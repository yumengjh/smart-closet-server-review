package com.smartcloset.security;

import com.smartcloset.image.ProcessingException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * One time line over the existing audit sources (design docs/design/2026-10-29-安全审计视图设计.md): {@code account_event}
 * (accounts, logins, denied access, invites, assistant commands), {@code management_operation_log} (management API writes),
 * {@code model_usage} and {@code generation_attempt} (model calls: who, when, which model, outcome; never prompts or content).
 * Read-only; every branch is filtered by time first so the union stays cheap.
 */
@Service
public class SecurityAuditQuery {
    public record Item(String id, long occurredAtMs, String category, String source, String type, String subject, String actor, String result, String detail) {}
    public record Page(List<Item> items, long total, int page, int size) {}
    public record Range(long fromMs, long toMsExclusive) {}

    static final Map<String, List<String>> ACCOUNT_EVENT_CATEGORIES = new LinkedHashMap<>();
    static {
        ACCOUNT_EVENT_CATEGORIES.put("AUTH", List.of("LOGIN_SUCCEEDED", "LOGIN_FAILED", "LOGIN_LOCKED", "PORTABLE_LOGIN_FAILED", "PASSWORD_CONFIRM_FAILED", "REGISTERED", "PASSWORD_CHANGED"));
        ACCOUNT_EVENT_CATEGORIES.put("ACCESS", List.of("ACCESS_DENIED", "CSRF_REJECTED", "MANAGE_AUTH_REJECTED"));
        ACCOUNT_EVENT_CATEGORIES.put("INVITE", List.of("INVITE_CREATED", "INVITE_REVOKED", "INVITE_USED", "INVITE_REJECTED"));
        ACCOUNT_EVENT_CATEGORIES.put("ASSISTANT", List.of("AGENT_COMMAND"));
    }
    /** Category names the filter accepts; ACCOUNT is every other account event, MANAGEMENT and MODEL come from their own tables. */
    public static final List<String> CATEGORIES = List.of("AUTH", "ACCESS", "ACCOUNT", "INVITE", "ASSISTANT", "MANAGEMENT", "MODEL");
    private static final Set<String> KNOWN_ACCOUNT_EVENT_TYPES = new java.util.HashSet<>();
    static { ACCOUNT_EVENT_CATEGORIES.values().forEach(KNOWN_ACCOUNT_EVENT_TYPES::addAll); }

    private final JdbcTemplate jdbc;
    private final AuditKey names;
    public SecurityAuditQuery(JdbcTemplate jdbc, AuditKey names) { this.jdbc = jdbc; this.names = names; }

    /** Default is the last 30 days ending today (business day); at most 366 days, like the other management feeds. */
    public static Range range(LocalDate from, LocalDate to) {
        LocalDate end = to == null ? QuotaPolicy.today() : to;
        LocalDate start = from == null ? end.minusDays(29) : from;
        if (start.isAfter(end)) throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "from 不能晚于 to。");
        if (ChronoUnit.DAYS.between(start, end) + 1 > 366) throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "时间范围最长 366 天。");
        return new Range(start.atStartOfDay(QuotaPolicy.ZONE).toInstant().toEpochMilli(), end.plusDays(1).atStartOfDay(QuotaPolicy.ZONE).toInstant().toEpochMilli());
    }

    /** Filter vocabulary for the page: category to the event types it can contain. */
    public Map<String, List<String>> catalog() {
        var out = new LinkedHashMap<String, List<String>>();
        for (String category : CATEGORIES) out.put(category, switch (category) {
            case "ACCOUNT" -> List.of("PROFILE_UPDATED", "SESSIONS_REVOKED", "DEACTIVATED", "ADMIN_USER_CREATED", "ADMIN_USER_ENABLED", "ADMIN_USER_DISABLED",
                    "ADMIN_ROLE_CHANGED", "ADMIN_PASSWORD_RESET", "ADMIN_SESSIONS_REVOKED", "ADMIN_QUOTA_CHANGED", "AUDIT_EXPORTED");
            case "MANAGEMENT" -> List.of("(管理接口写操作，类型即操作名)");
            case "MODEL" -> List.of("MODEL_CALL", "MODEL_ATTEMPT");
            default -> ACCOUNT_EVENT_CATEGORIES.get(category);
        });
        return out;
    }

    /**
     * @param username matches the account an event is about; for failed logins it also matches the one-way key of that typed name
     * @param category one of {@link #CATEGORIES}, or null
     * @param type exact event type (e.g. LOGIN_FAILED, MODEL_CALL, or a management operation name), or null
     */
    public Page search(String username, String category, String type, Range range, int page, int size) {
        if (category != null && !category.isBlank() && !CATEGORIES.contains(category))
            throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "未知的事件分类。");
        String cat = category == null || category.isBlank() ? null : category;
        String kind = type == null || type.isBlank() ? null : type.strip();
        String user = username == null || username.isBlank() ? null : username.strip();
        var sql = new StringBuilder();
        var args = new ArrayList<Object>();
        appendBranch(sql, args, accountEvents(cat, kind, user, range));
        appendBranch(sql, args, management(cat, kind, user, range));
        appendBranch(sql, args, modelUsage(cat, kind, user, range));
        appendBranch(sql, args, attempts(cat, kind, user, range));
        if (sql.isEmpty()) return new Page(List.of(), 0, page, size);
        String union = sql.toString();
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM (" + union + ") u", Long.class, args.toArray());
        var pageArgs = new ArrayList<>(args); pageArgs.add(size); pageArgs.add((long) (page - 1) * size);
        var items = jdbc.query("SELECT id,t,source,type,subject,actor,result,detail FROM (" + union + ") u ORDER BY t DESC, id LIMIT ? OFFSET ?",
                (r, n) -> new Item(r.getString(1), r.getLong(2), categoryOf(r.getString(3), r.getString(4)), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7), r.getString(8)),
                pageArgs.toArray());
        return new Page(items, total == null ? 0 : total, page, size);
    }

    static String categoryOf(String source, String type) {
        return switch (source) {
            case "MANAGEMENT_LOG" -> "MANAGEMENT";
            case "MODEL_USAGE", "GENERATION_ATTEMPT" -> "MODEL";
            default -> ACCOUNT_EVENT_CATEGORIES.entrySet().stream().filter(e -> e.getValue().contains(type)).map(Map.Entry::getKey).findFirst().orElse("ACCOUNT");
        };
    }

    private record Branch(String sql, List<Object> args) {}
    private static void appendBranch(StringBuilder sql, List<Object> args, Branch branch) {
        if (branch == null) return;
        if (!sql.isEmpty()) sql.append(" UNION ALL ");
        sql.append(branch.sql());
        args.addAll(branch.args());
    }

    private Branch accountEvents(String category, String type, String user, Range range) {
        if ("MANAGEMENT".equals(category) || "MODEL".equals(category)) return null;
        var where = new StringBuilder(" WHERE occurred_at_ms>=? AND occurred_at_ms<?");
        var args = new ArrayList<Object>(List.of(range.fromMs(), range.toMsExclusive()));
        if (category != null) {
            if ("ACCOUNT".equals(category)) {
                where.append(" AND action NOT IN (").append(String.join(",", KNOWN_ACCOUNT_EVENT_TYPES.stream().map(t -> "?").toList())).append(")");
                args.addAll(KNOWN_ACCOUNT_EVENT_TYPES);
            } else {
                var types = ACCOUNT_EVENT_CATEGORIES.get(category);
                where.append(" AND action IN (").append(String.join(",", types.stream().map(t -> "?").toList())).append(")");
                args.addAll(types);
            }
        }
        if (type != null) { where.append(" AND action=?"); args.add(type); }
        if (user != null) { where.append(" AND username IN (?,?,?)"); args.addAll(names.matchingKeys(user)); }
        return new Branch("SELECT id,occurred_at_ms t,'ACCOUNT_EVENT' source,action type,username subject,actor,CAST(NULL AS VARCHAR(16)) result,detail FROM account_event" + where, args);
    }

    private static Branch management(String category, String type, String user, Range range) {
        if (category != null && !"MANAGEMENT".equals(category)) return null;
        var where = new StringBuilder(" WHERE occurred_at_ms>=? AND occurred_at_ms<?");
        var args = new ArrayList<Object>(List.of(range.fromMs(), range.toMsExclusive()));
        if (type != null) { where.append(" AND action=?"); args.add(type); }
        if (user != null) { where.append(" AND target_username=?"); args.add(user); }
        return new Branch("SELECT id,occurred_at_ms t,'MANAGEMENT_LOG' source,action type,COALESCE(target_username,'-') subject,"
                + "COALESCE(operator,key_id) actor,result,detail FROM management_operation_log" + where, args);
    }

    private static Branch modelUsage(String category, String type, String user, Range range) {
        if (category != null && !"MODEL".equals(category)) return null;
        if (type != null && !"MODEL_CALL".equals(type)) return null;
        var where = new StringBuilder(" WHERE created_at_ms>=? AND created_at_ms<?");
        var args = new ArrayList<Object>(List.of(range.fromMs(), range.toMsExclusive()));
        if (user != null) { where.append(" AND owner_username=?"); args.add(user); }
        return new Branch("SELECT id,created_at_ms t,'MODEL_USAGE' source,'MODEL_CALL' type,owner_username subject,owner_username actor,"
                + "CASE WHEN status<>'OK' THEN status WHEN input_tokens IS NULL AND output_tokens IS NULL THEN 'UNKNOWN' ELSE 'OK' END result,"
                + "'feature=' || feature || ',model=' || COALESCE(model,'') || ',inputTokens=' || COALESCE(CAST(input_tokens AS VARCHAR),'?')"
                + " || ',outputTokens=' || COALESCE(CAST(output_tokens AS VARCHAR),'?') || COALESCE(',error=' || error_code,'') detail FROM model_usage" + where, args);
    }

    private static Branch attempts(String category, String type, String user, Range range) {
        if (category != null && !"MODEL".equals(category)) return null;
        if (type != null && !"MODEL_ATTEMPT".equals(type)) return null;
        var where = new StringBuilder(" WHERE a.started_at_ms>=? AND a.started_at_ms<?");
        var args = new ArrayList<Object>(List.of(range.fromMs(), range.toMsExclusive()));
        if (user != null) { where.append(" AND j.owner_username=?"); args.add(user); }
        return new Branch("SELECT a.id id,a.started_at_ms t,'GENERATION_ATTEMPT' source,'MODEL_ATTEMPT' type,COALESCE(j.owner_username,'-') subject,"
                + "COALESCE(j.owner_username,'-') actor,a.status result,'provider=' || a.provider_id || ',model=' || a.model_id"
                + " || COALESCE(',error=' || a.error_code,'') detail FROM generation_attempt a JOIN workflow_job j ON j.id=a.job_id" + where, args);
    }
}
