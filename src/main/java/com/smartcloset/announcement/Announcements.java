package com.smartcloset.announcement;

import com.smartcloset.announcement.AnnouncementAudience.Audience;
import com.smartcloset.billing.EntitlementService;
import com.smartcloset.image.ProcessingException;
import com.smartcloset.storage.BlobStore;
import jakarta.validation.constraints.NotNull;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Announcements and their slots (docs/design/2026-12-17-公告：投放位置、曝光与阅读统计设计.md): storage, the state that follows from
 * the publish action and the clock, the management operations, the pictures, and a 30 second snapshot of what can be live that any
 * change throws away. Nothing here knows who is looking; {@link AnnouncementDelivery} does that.
 */
@Service
public class Announcements {
    public static final List<String> SLOTS = List.of("TOP_BAR", "LOGIN", "INBOX");
    public static final List<String> FREQUENCIES = List.of("ONCE", "DAILY", "EVERY_OPEN", "UNTIL_CLOSED");
    public static final List<String> LEVELS = List.of("INFO", "FEATURE", "EVENT", "IMPORTANT");
    public static final List<String> STATES = List.of("DRAFT", "TESTING", "SCHEDULED", "LIVE", "ENDED", "WITHDRAWN");
    public static final int MAX_TITLE = 30, MAX_SUMMARY = 60, MAX_BODY = 2000, MAX_ACTION_TEXT = 8;
    static final long DAY = 86_400_000L, SNAPSHOT_MS = 30_000L;
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Logger log = LoggerFactory.getLogger(Announcements.class);
    private static final Pattern ROUTE = Pattern.compile("^/[A-Za-z0-9/_\\-?=&.]{0,199}$");
    private static final Pattern HTTPS = Pattern.compile("^https://[^\\s<>\"'\\\\]{1,380}$");
    private static final Pattern ID = Pattern.compile("[0-9a-fA-F-]{36}");

    public record Placement(String slot, String frequency) {}
    public record Action(String text, String url) {}

    /** The stored row, parsed. */
    record Row(String id, String title, String summary, String body, String level, String imageKey, String thumbKey, Action action,
               boolean closable, int weight, long startsAtMs, long endsAtMs, String publishState, boolean hideInInbox, Audience audience,
               List<Placement> placements, int contentVersion, long revision, String createdBy, String updatedBy, long createdAtMs,
               long updatedAtMs, Long publishedAtMs) {
        String state(long now) {
            return switch (publishState) {
                case "PUBLISHED" -> now < startsAtMs ? "SCHEDULED" : now < endsAtMs ? "LIVE" : "ENDED";
                default -> publishState;
            };
        }
        boolean live(long now) { return "PUBLISHED".equals(publishState) && startsAtMs <= now && now < endsAtMs; }
        Placement placement(String slot) { return placements.stream().filter(p -> p.slot().equals(slot)).findFirst().orElse(null); }
    }
    record SlotRow(String slot, boolean enabled, int maxItems, String defaultFrequency, String note, long revision, long updatedAtMs) {}
    record Snapshot(long loadedAt, List<Row> rows, Map<String, SlotRow> slots) {}

    public record QuickStats(long impressionUsers, long readUsers, long clickUsers, Double readRate, Double clickRate) {}
    /** Full announcement as the management platform sees it. */
    public record Managed(String id, long revision, int contentVersion, String title, String summary, String body, String level, boolean hasImage,
                          Action action, boolean closable, int weight, long startsAtMs, long endsAtMs, String publishState, String state,
                          boolean hideInInbox, List<Placement> placements, Audience audience, String createdBy, String updatedBy,
                          long createdAtMs, long updatedAtMs, Long publishedAtMs) {}
    /** A list row: the announcement without its body, with the headline numbers of the current content version. */
    public record Item(String id, long revision, int contentVersion, String title, String summary, String level, boolean hasImage,
                       Action action, boolean closable, int weight, long startsAtMs, long endsAtMs, String publishState, String state,
                       boolean hideInInbox, List<Placement> placements, Audience audience, String createdBy, String updatedBy,
                       long createdAtMs, long updatedAtMs, Long publishedAtMs, QuickStats stats) {}
    public record Page(List<Item> items, int page, int size, long total, Map<String, Long> counts) {}
    public record Query(String state, String level, String slot, String q, int page, int size) {}

    /** Writable fields of a new announcement; absent ones take defaults (INFO, closable, weight 0, one week from now, INBOX only). */
    public record Fields(@NotNull String title, String summary, String body, String level, Action action, Boolean closable, Integer weight,
                         Long startsAtMs, Long endsAtMs, List<Placement> placements, Audience audience) {}
    /** Absent fields stay; an empty summary or body clears it; an action with empty text and url clears the button. */
    public record Patch(@NotNull Long revision, String title, String summary, String body, String level, Action action, Boolean closable,
                        Integer weight, Long startsAtMs, Long endsAtMs, List<Placement> placements, Audience audience, Boolean bumpContentVersion) {}
    public record Revision(@NotNull Long revision) {}
    public record Withdraw(@NotNull Long revision, Boolean removeFromInbox) {}
    public record AudienceCountRequest(@NotNull Audience audience) {}
    public record AudienceCount(Long accounts, boolean approximate, boolean capped) {}
    public record SlotView(String slot, boolean enabled, int maxItems, String defaultFrequency, String note, long revision, long updatedAtMs, int liveCount) {}
    public record SlotChange(@NotNull Long revision, @NotNull Boolean enabled, @NotNull Integer maxItems, @NotNull String defaultFrequency, String note) {}
    public record Preview(byte[] bytes, String contentType) {}

    private static final String COLS = "id,title,summary,body,level,image_key,thumb_key,action_text,action_url,closable,weight,starts_at_ms,ends_at_ms,"
            + "publish_state,hide_in_inbox,audience_json,placements_json,content_version,revision,created_by,updated_by,created_at_ms,updated_at_ms,published_at_ms";

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AnnouncementProperties properties;
    private final AnnouncementAudience audiences;
    private final AnnouncementImages images;
    private final AnnouncementStats stats;
    private final EntitlementService entitlements;
    private final BlobStore store;
    private final ObjectMapper json;
    private final LongSupplier clock;
    private volatile Snapshot snapshot;

    @Autowired
    public Announcements(JdbcTemplate db, PlatformTransactionManager transactions, AnnouncementProperties properties, AnnouncementAudience audiences,
                         AnnouncementImages images, AnnouncementStats stats, EntitlementService entitlements, BlobStore store, ObjectMapper json) {
        this.db = db; this.tx = new TransactionTemplate(transactions); this.properties = properties; this.audiences = audiences;
        this.images = images; this.stats = stats; this.entitlements = entitlements; this.store = store; this.json = json; this.clock = System::currentTimeMillis;
    }

    public AnnouncementProperties properties() { return properties; }
    public boolean enabled() { return properties.enabled(); }
    long now() { return clock.getAsLong(); }

    // ---- snapshot (read side) -----------------------------------------------------------------------------------------------

    /** Everything that is not a draft and is recent enough to matter: what delivery filters per person. */
    Snapshot snapshot() {
        var current = snapshot;
        long now = now();
        if (current != null && now - current.loadedAt() < SNAPSHOT_MS) return current;
        long cutoff = now - properties.inboxKeepDays() * DAY;
        var rows = db.query("SELECT " + COLS + " FROM announcement WHERE publish_state<>'DRAFT' AND (ends_at_ms>? OR updated_at_ms>?) ORDER BY id",
                (r, i) -> row(r), cutoff, cutoff);
        var slots = new LinkedHashMap<String, SlotRow>();
        for (var slot : readSlots()) slots.put(slot.slot(), slot);
        return snapshot = new Snapshot(now, List.copyOf(rows), Map.copyOf(slots));
    }

    /** Throws away the 30 second snapshot; every write calls it, tests that edit rows directly do too. */
    public void invalidate() { snapshot = null; }

    // ---- management: reads --------------------------------------------------------------------------------------------------

    public Managed get(String id) { return managed(row(id), now()); }

    public Page list(Query query) {
        if (query.state() != null && !STATES.contains(query.state())) throw invalid("state 取值不正确。");
        if (query.level() != null && !LEVELS.contains(query.level())) throw invalid("level 取值不正确。");
        if (query.slot() != null && !SLOTS.contains(query.slot())) throw invalid("slot 取值不正确。");
        long now = now();
        var where = new StringBuilder(" WHERE 1=1");
        var args = new ArrayList<Object>();
        if (query.level() != null) { where.append(" AND level=?"); args.add(query.level()); }
        if (query.slot() != null) { where.append(" AND placements_json LIKE ?"); args.add("%\"slot\":\"" + query.slot() + "\"%"); }
        if (query.q() != null && !query.q().isBlank()) {
            String like = "%" + query.q().strip().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            where.append(" AND (LOWER(title) LIKE ? ESCAPE '\\' OR LOWER(COALESCE(summary,'')) LIKE ? ESCAPE '\\')");
            args.add(like); args.add(like);
        }
        var counts = new LinkedHashMap<String, Long>();
        for (String s : STATES) counts.put(s, 0L);
        var countArgs = new ArrayList<Object>(List.of(now, now)); countArgs.addAll(args);
        db.query("SELECT st, COUNT(*) FROM (SELECT CASE WHEN publish_state='PUBLISHED' THEN (CASE WHEN starts_at_ms>? THEN 'SCHEDULED' "
                + "WHEN ends_at_ms>? THEN 'LIVE' ELSE 'ENDED' END) ELSE publish_state END AS st FROM announcement" + where + ") t GROUP BY st",
                (ResultSet r) -> { counts.put(r.getString(1), r.getLong(2)); }, countArgs.toArray());
        if (query.state() != null) {
            switch (query.state()) {
                case "SCHEDULED" -> { where.append(" AND publish_state='PUBLISHED' AND starts_at_ms>?"); args.add(now); }
                case "LIVE" -> { where.append(" AND publish_state='PUBLISHED' AND starts_at_ms<=? AND ends_at_ms>?"); args.add(now); args.add(now); }
                case "ENDED" -> { where.append(" AND publish_state='PUBLISHED' AND ends_at_ms<=?"); args.add(now); }
                default -> { where.append(" AND publish_state=?"); args.add(query.state()); }
            }
        }
        int p = Math.max(1, query.page()), n = Math.clamp(query.size(), 1, 100);
        Long total = db.queryForObject("SELECT COUNT(*) FROM announcement" + where, Long.class, args.toArray());
        var pageArgs = new ArrayList<>(args); pageArgs.add(n); pageArgs.add((long) (p - 1) * n);
        var rows = db.query("SELECT " + COLS + " FROM announcement" + where + " ORDER BY updated_at_ms DESC, id LIMIT ? OFFSET ?", (r, i) -> row(r), pageArgs.toArray());
        var quick = stats.quick(rows);
        var items = rows.stream().map(r -> item(r, now, quick.get(r.id()))).toList();
        return new Page(items, p, n, total == null ? 0 : total, counts);
    }

    // ---- management: writes -------------------------------------------------------------------------------------------------

    public Managed create(Fields f, String operator) {
        long now = now();
        String id = UUID.randomUUID().toString();
        var row = new Row(id, "", null, null, "INFO", null, null, null, true, 0, now, now + 7 * DAY, "DRAFT", false, Audience.empty(),
                List.of(new Placement("INBOX", null)), 1, 1, who(operator), who(operator), now, now, null);
        row = apply(row, f.title(), f.summary(), f.body(), f.level(), f.action(), f.closable(), f.weight(), f.startsAtMs(), f.endsAtMs(), f.placements(), f.audience());
        check(row);
        insert(row);
        invalidate();
        return get(id);
    }

    public Managed patch(String id, Patch p, String operator) {
        long now = now();
        var current = row(id);
        requireRevision(current, p.revision());
        var next = apply(current, p.title(), p.summary(), p.body(), p.level(), p.action(), p.closable(), p.weight(), p.startsAtMs(), p.endsAtMs(), p.placements(), p.audience());
        check(next);
        int version = Boolean.TRUE.equals(p.bumpContentVersion()) ? current.contentVersion() + 1 : current.contentVersion();
        int changed = db.update("UPDATE announcement SET title=?,summary=?,body=?,level=?,action_text=?,action_url=?,closable=?,weight=?,starts_at_ms=?,ends_at_ms=?,"
                + "audience_json=?,placements_json=?,content_version=?,revision=revision+1,updated_by=?,updated_at_ms=? WHERE id=? AND revision=?",
                next.title(), next.summary(), next.body(), next.level(), next.action() == null ? null : next.action().text(),
                next.action() == null ? null : next.action().url(), next.closable(), next.weight(), next.startsAtMs(), next.endsAtMs(),
                write(next.audience()), write(next.placements()), version, who(operator), now, id, current.revision());
        if (changed == 0) throw conflict();
        invalidate();
        return get(id);
    }

    /** DRAFT, TESTING or WITHDRAWN to TESTING; needs a tester list. */
    public Managed test(String id, long revision, String operator) {
        var current = row(id);
        requireRevision(current, revision);
        if ("PUBLISHED".equals(current.publishState())) throw state("已发布的公告要先撤下才能再发给测试名单。");
        if (current.audience().testerNames().isEmpty()) throw new ProcessingException(HttpStatus.BAD_REQUEST, "ANNOUNCEMENT_TESTERS_REQUIRED", "请先填写测试名单。");
        check(current);
        transition(current, "TESTING", null, operator);
        return get(id);
    }

    public Managed publish(String id, long revision, String operator) {
        var current = row(id);
        requireRevision(current, revision);
        if ("PUBLISHED".equals(current.publishState())) throw state("这条公告已经发布了。");
        long now = now();
        check(current);
        if (current.endsAtMs() <= now) throw invalid("结束时间已经过了，请先改结束时间。");
        if (current.placements().isEmpty()) throw invalid("至少要选一个投放位置。");
        // Receipts made while testing never count; after publishing the testers see the real thing with a clean slate.
        boolean wasTesting = "TESTING".equals(current.publishState());
        tx.executeWithoutResult(s -> {
            if (wasTesting) db.update("DELETE FROM announcement_receipt WHERE announcement_id=? AND counted=FALSE", id);
            int changed = db.update("UPDATE announcement SET publish_state='PUBLISHED',hide_in_inbox=FALSE,published_at_ms=?,revision=revision+1,updated_by=?,updated_at_ms=? "
                    + "WHERE id=? AND revision=?", now, who(operator), now, id, current.revision());
            if (changed == 0) throw conflict();
        });
        invalidate();
        return get(id);
    }

    public Managed withdraw(String id, long revision, boolean removeFromInbox, String operator) {
        var current = row(id);
        requireRevision(current, revision);
        if (!"PUBLISHED".equals(current.publishState()) && !"TESTING".equals(current.publishState())) throw state("只有测试中或已发布的公告可以撤下。");
        transition(current, "WITHDRAWN", removeFromInbox, operator);
        return get(id);
    }

    /** Deletes for good with receipts and statistics (cascade); the files go after the commit. */
    public Managed delete(String id) {
        var found = get(id);
        var keys = new ArrayList<String>();
        tx.executeWithoutResult(s -> {
            var row = lock(id);
            if (row == null) throw missing();
            keys.addAll(java.util.stream.Stream.of(row.imageKey(), row.thumbKey()).filter(Objects::nonNull).toList());
            db.update("DELETE FROM announcement WHERE id=?", id);
            afterCommit(() -> keys.forEach(this::deleteObject));
        });
        invalidate();
        return found;
    }

    public Managed putImage(String id, String type, byte[] bytes, String operator) {
        get(id);
        var encoded = images.encode(type, bytes);
        String base = "announcements/" + id + "/" + UUID.randomUUID();
        String full = base + ".webp", thumb = base + "-thumb.webp";
        try {
            tx.executeWithoutResult(s -> {
                var previous = lock(id);
                if (previous == null) throw missing();
                try { store.put(full, encoded.full(), AnnouncementImages.TYPE); store.put(thumb, encoded.thumb(), AnnouncementImages.TYPE); }
                catch (IOException e) { throw new UncheckedIOException(e); }
                afterCompletion(committed -> {
                    if (!committed) { deleteObject(full); deleteObject(thumb); }
                    else { if (previous.imageKey() != null) deleteObject(previous.imageKey()); if (previous.thumbKey() != null) deleteObject(previous.thumbKey()); }
                });
                db.update("UPDATE announcement SET image_key=?,thumb_key=?,revision=revision+1,updated_by=?,updated_at_ms=? WHERE id=?", full, thumb, who(operator), now(), id);
            });
        } catch (UncheckedIOException e) {
            deleteObject(full); deleteObject(thumb);
            throw new ProcessingException(HttpStatus.INTERNAL_SERVER_ERROR, "ANNOUNCEMENT_IMAGE_FAILED", "配图保存失败，请稍后再试。");
        }
        invalidate();
        return get(id);
    }

    public Managed removeImage(String id, String operator) {
        get(id);
        tx.executeWithoutResult(s -> {
            var previous = lock(id);
            if (previous == null) throw missing();
            if (previous.imageKey() == null) return;
            db.update("UPDATE announcement SET image_key=NULL,thumb_key=NULL,revision=revision+1,updated_by=?,updated_at_ms=? WHERE id=?", who(operator), now(), id);
            afterCommit(() -> { deleteObject(previous.imageKey()); if (previous.thumbKey() != null) deleteObject(previous.thumbKey()); });
        });
        invalidate();
        return get(id);
    }

    /** Bytes of the picture for the management preview (drafts included) or for end users; null when there is none. */
    Preview picture(Row row, boolean thumb) throws IOException {
        String key = thumb ? row.thumbKey() : row.imageKey();
        if (key == null) return null;
        byte[] bytes = store.get(key);
        return bytes == null ? null : new Preview(bytes, AnnouncementImages.TYPE);
    }

    public Preview preview(String id, boolean thumb) throws IOException {
        var preview = picture(row(id), thumb);
        if (preview == null) throw new ProcessingException(HttpStatus.NOT_FOUND, "ANNOUNCEMENT_IMAGE_NOT_FOUND", "这条公告没有配图。");
        return preview;
    }

    // ---- slots --------------------------------------------------------------------------------------------------------------

    public List<SlotView> slots() {
        long now = now();
        var rows = snapshot().rows();
        return readSlots().stream().map(s -> new SlotView(s.slot(), s.enabled(), s.maxItems(), s.defaultFrequency(), s.note(), s.revision(), s.updatedAtMs(),
                (int) rows.stream().filter(r -> r.live(now) && r.placement(s.slot()) != null).count())).toList();
    }

    public SlotView updateSlot(String slot, SlotChange change) {
        if (!SLOTS.contains(slot)) throw new ProcessingException(HttpStatus.NOT_FOUND, "ANNOUNCEMENT_SLOT_NOT_FOUND", "没有这个位置。");
        var current = readSlots().stream().filter(s -> s.slot().equals(slot)).findFirst().orElseThrow();
        if (change.revision() != current.revision()) throw slotConflict();
        if (!FREQUENCIES.contains(change.defaultFrequency())) throw invalid("defaultFrequency 取值不正确。");
        boolean banner = "TOP_BAR".equals(slot);
        int max = change.maxItems();
        // Fixed slots (LOGIN: one; INBOX: unlimited) take back exactly the stored value, so the platform can send the form as it got it.
        if (banner ? max < 1 || max > 3 : max != current.maxItems())
            throw invalid(banner ? "这个位置每次最多显示 1 到 3 条。" : "这个位置的条数是固定的，不能修改。");
        String note = change.note() == null || change.note().isBlank() ? null : change.note().strip();
        if (note != null && (note.codePointCount(0, note.length()) > 400 || note.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n'))) throw invalid("说明最多 400 个字。");
        int changed = db.update("UPDATE announcement_slot SET enabled=?,max_items=?,default_frequency=?,note=?,revision=revision+1,updated_at_ms=? WHERE slot_key=? AND revision=?",
                change.enabled(), max, change.defaultFrequency(), note, now(), slot, current.revision());
        if (changed == 0) throw slotConflict();
        invalidate();
        return slots().stream().filter(s -> s.slot().equals(slot)).findFirst().orElseThrow();
    }

    /** Accounts an audience would reach (design 8): only a number, and only from 20 up. Platform and version cannot be predicted. */
    public AudienceCount audienceCount(Audience raw) {
        var audience = audiences.normalize(raw);
        long now = now();
        boolean billingOn = entitlements.enabled(), approximate = false;
        var where = new ArrayList<String>(List.of("u.enabled=1"));
        var args = new ArrayList<Object>();
        for (JsonNode condition : audience.conditions()) {
            var estimate = audiences.estimate(condition, now, billingOn);
            approximate |= estimate.approximate();
            if (estimate.where() != null) { where.add("(" + estimate.where() + ")"); args.addAll(estimate.args()); }
        }
        Long count = db.queryForObject("SELECT COUNT(*) FROM closet_user u WHERE " + String.join(" AND ", where), Long.class, args.toArray());
        long n = count == null ? 0 : count;
        return n < 20 ? new AudienceCount(null, approximate, true) : new AudienceCount(n, approximate, false);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------------

    private void transition(Row current, String to, Boolean hideInInbox, String operator) {
        long now = now();
        int changed = db.update("UPDATE announcement SET publish_state=?,hide_in_inbox=?,revision=revision+1,updated_by=?,updated_at_ms=? WHERE id=? AND revision=?",
                to, hideInInbox != null ? hideInInbox : current.hideInInbox(), who(operator), now, current.id(), current.revision());
        if (changed == 0) throw conflict();
        invalidate();
    }

    /** Merges the given fields onto a row; null means unchanged. */
    private Row apply(Row row, String title, String summary, String body, String level, Action action, Boolean closable, Integer weight,
                      Long startsAtMs, Long endsAtMs, List<Placement> placements, Audience audience) {
        String newTitle = title == null ? row.title() : clean(title, false);
        String newSummary = summary == null ? row.summary() : blankToNull(clean(summary, false));
        String newBody = body == null ? row.body() : blankToNull(clean(body, true));
        Action newAction = row.action();
        if (action != null) {
            String text = action.text() == null ? "" : clean(action.text(), false), url = action.url() == null ? "" : action.url().strip();
            newAction = text.isEmpty() && url.isEmpty() ? null : new Action(text, url);
        }
        List<Placement> newPlacements = row.placements();
        if (placements != null) {
            var seen = new LinkedHashSet<String>();
            var list = new ArrayList<Placement>();
            for (var p : placements) {
                if (p == null || p.slot() == null || !SLOTS.contains(p.slot())) throw invalid("投放位置不正确。");
                if (!seen.add(p.slot())) throw invalid("同一个位置只能投放一次：" + p.slot() + "。");
                if (p.frequency() != null && !FREQUENCIES.contains(p.frequency())) throw invalid("投放频率不正确。");
                list.add(new Placement(p.slot(), "INBOX".equals(p.slot()) ? null : p.frequency()));
            }
            newPlacements = List.copyOf(list);
        }
        Audience newAudience = audience == null ? row.audience() : audiences.normalize(audience);
        return new Row(row.id(), newTitle, newSummary, newBody, level == null ? row.level() : level, row.imageKey(), row.thumbKey(), newAction,
                closable == null ? row.closable() : closable, weight == null ? row.weight() : weight, startsAtMs == null ? row.startsAtMs() : startsAtMs,
                endsAtMs == null ? row.endsAtMs() : endsAtMs, row.publishState(), row.hideInInbox(), newAudience, newPlacements, row.contentVersion(),
                row.revision(), row.createdBy(), row.updatedBy(), row.createdAtMs(), row.updatedAtMs(), row.publishedAtMs());
    }

    /** Rules of design section 3 that hold for every saved announcement, draft or not. */
    private void check(Row r) {
        int title = r.title().codePointCount(0, r.title().length());
        if (title < 1 || title > MAX_TITLE) throw invalid("标题须为 1 到 " + MAX_TITLE + " 个字。");
        if (r.summary() != null && r.summary().codePointCount(0, r.summary().length()) > MAX_SUMMARY) throw invalid("摘要最多 " + MAX_SUMMARY + " 个字。");
        if (r.body() != null && r.body().codePointCount(0, r.body().length()) > MAX_BODY) throw invalid("正文最多 " + MAX_BODY + " 个字。");
        if (!LEVELS.contains(r.level())) throw invalid("级别不正确。");
        if (r.weight() < 0 || r.weight() > 100) throw invalid("置顶权重须在 0 到 100 之间。");
        if (r.startsAtMs() <= 0 || r.endsAtMs() <= r.startsAtMs()) throw invalid("结束时间须晚于开始时间。");
        if (r.endsAtMs() - r.startsAtMs() > properties.maxDurationDays() * DAY) throw invalid("一条公告最长展示 " + properties.maxDurationDays() + " 天。");
        var action = r.action();
        if (action != null) {
            int text = action.text().codePointCount(0, action.text().length());
            if (text < 1 || text > MAX_ACTION_TEXT) throw invalid("按钮文字须为 1 到 " + MAX_ACTION_TEXT + " 个字。");
            if (!(ROUTE.matcher(action.url()).matches() && !action.url().startsWith("//") || HTTPS.matcher(action.url()).matches()))
                throw invalid("按钮链接只收站内路径或 https 链接。");
        }
        if (!r.closable()) {
            boolean quiet = r.placements().stream().allMatch(p -> List.of("TOP_BAR", "INBOX", "LOGIN").contains(p.slot()));
            if (!"IMPORTANT".equals(r.level()) || !quiet) throw invalid("只有“重要”级别、只投放在顶部条、登录页或消息中心的公告可以设为不可关闭。");
        }
    }

    private static String clean(String value, boolean multiline) {
        var out = new StringBuilder(value.length());
        value.replace("\r\n", "\n").codePoints().forEach(c -> {
            if (!Character.isISOControl(c) || multiline && (c == '\n' || c == '\t')) out.appendCodePoint(c);
        });
        return out.toString().strip();
    }
    private static String blankToNull(String value) { return value == null || value.isBlank() ? null : value; }

    /** The operator's display name from the signed X-Operator header, URL-encoded or plain; at most 80 characters. */
    private static String who(String operator) {
        if (operator == null || operator.isBlank()) return null;
        String name = operator.strip();
        try { name = java.net.URLDecoder.decode(name, java.nio.charset.StandardCharsets.UTF_8); } catch (IllegalArgumentException keep) { /* not encoded */ }
        name = clean(name, false);
        if (name.isEmpty()) return null;
        return name.codePointCount(0, name.length()) <= 80 ? name : name.substring(0, name.offsetByCodePoints(0, 80));
    }

    private void insert(Row r) {
        db.update("INSERT INTO announcement(" + COLS + ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                r.id(), r.title(), r.summary(), r.body(), r.level(), null, null, r.action() == null ? null : r.action().text(),
                r.action() == null ? null : r.action().url(), r.closable(), r.weight(), r.startsAtMs(), r.endsAtMs(), r.publishState(), r.hideInInbox(),
                write(r.audience()), write(r.placements()), r.contentVersion(), r.revision(), r.createdBy(), r.updatedBy(), r.createdAtMs(), r.updatedAtMs(), r.publishedAtMs());
    }

    private String write(Object value) { return json.writeValueAsString(value); }

    Row row(String id) {
        if (id == null || !ID.matcher(id).matches()) throw missing();
        var rows = db.query("SELECT " + COLS + " FROM announcement WHERE id=?", (r, i) -> row(r), id);
        if (rows.isEmpty()) throw missing();
        return rows.getFirst();
    }

    private Row lock(String id) {
        var rows = db.query("SELECT " + COLS + " FROM announcement WHERE id=? FOR UPDATE", (r, i) -> row(r), id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private Row row(ResultSet r) throws SQLException {
        String actionText = r.getString(8), actionUrl = r.getString(9);
        Long published = r.getLong(24);
        if (r.wasNull()) published = null;
        return new Row(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7),
                actionText == null || actionUrl == null ? null : new Action(actionText, actionUrl), r.getBoolean(10), r.getInt(11), r.getLong(12), r.getLong(13),
                r.getString(14), r.getBoolean(15), audience(r.getString(16)), placements(r.getString(17)), r.getInt(18), r.getLong(19), r.getString(20),
                r.getString(21), r.getLong(22), r.getLong(23), published);
    }

    /** A stored audience this version cannot read never matches anybody. */
    private Audience audience(String text) {
        try {
            var parsed = json.readValue(text, Audience.class);
            return parsed == null ? unreadable() : parsed;
        } catch (RuntimeException e) { return unreadable(); }
    }
    private Audience unreadable() { return new Audience(AnnouncementAudience.VERSION, List.of((JsonNode) JsonNodeFactory.instance.objectNode().put("type", "UNREADABLE")), List.of()); }

    private List<Placement> placements(String text) {
        // Slots removed by V101 may still sit in older rows; they are dropped on read.
        try { return json.readValue(text, new TypeReference<List<Placement>>() {}).stream().filter(p -> p != null && SLOTS.contains(p.slot())).toList(); }
        catch (RuntimeException e) { log.warn("announcement placements unreadable"); return List.of(); }
    }

    private List<SlotRow> readSlots() {
        return db.query("SELECT slot_key,enabled,max_items,default_frequency,note,revision,updated_at_ms FROM announcement_slot ORDER BY slot_key",
                (r, i) -> new SlotRow(r.getString(1), r.getBoolean(2), r.getInt(3), r.getString(4), r.getString(5), r.getLong(6), r.getLong(7))).stream()
                .sorted(java.util.Comparator.comparingInt(s -> SLOTS.indexOf(s.slot()))).toList();
    }

    Managed managed(Row r, long now) {
        return new Managed(r.id(), r.revision(), r.contentVersion(), r.title(), r.summary(), r.body(), r.level(), r.imageKey() != null, r.action(), r.closable(),
                r.weight(), r.startsAtMs(), r.endsAtMs(), r.publishState(), r.state(now), r.hideInInbox(), r.placements(), r.audience(), r.createdBy(),
                r.updatedBy(), r.createdAtMs(), r.updatedAtMs(), r.publishedAtMs());
    }

    private Item item(Row r, long now, QuickStats quick) {
        return new Item(r.id(), r.revision(), r.contentVersion(), r.title(), r.summary(), r.level(), r.imageKey() != null, r.action(), r.closable(), r.weight(),
                r.startsAtMs(), r.endsAtMs(), r.publishState(), r.state(now), r.hideInInbox(), r.placements(), r.audience(), r.createdBy(), r.updatedBy(),
                r.createdAtMs(), r.updatedAtMs(), r.publishedAtMs(), quick == null ? new QuickStats(0, 0, 0, null, null) : quick);
    }

    private void requireRevision(Row row, long revision) { if (row.revision() != revision) throw conflict(); }

    private void deleteObject(String key) {
        try { store.delete(key); }
        catch (IOException e) { log.error("Failed to remove announcement picture {}", key, e); }
    }

    private static void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { action.run(); }
        });
    }
    private static void afterCompletion(java.util.function.Consumer<Boolean> action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) { action.accept(status == STATUS_COMMITTED); }
        });
    }

    static ProcessingException invalid(String message) { return new ProcessingException(HttpStatus.BAD_REQUEST, "ANNOUNCEMENT_INVALID", message); }
    static ProcessingException missing() { return new ProcessingException(HttpStatus.NOT_FOUND, "ANNOUNCEMENT_NOT_FOUND", "没有找到这条公告。"); }
    private static ProcessingException state(String message) { return new ProcessingException(HttpStatus.CONFLICT, "ANNOUNCEMENT_STATE_INVALID", message); }
    private static ProcessingException conflict() {
        return new ProcessingException(HttpStatus.CONFLICT, "ANNOUNCEMENT_REVISION_CONFLICT", "这条公告刚被别人改过，请刷新后再改。");
    }
    private static ProcessingException slotConflict() {
        return new ProcessingException(HttpStatus.CONFLICT, "ANNOUNCEMENT_SLOT_CONFLICT", "这个位置刚被别人改过，请刷新后再改。");
    }
}
