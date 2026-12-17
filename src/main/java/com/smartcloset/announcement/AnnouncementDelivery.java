package com.smartcloset.announcement;

import com.smartcloset.announcement.Announcements.Action;
import com.smartcloset.announcement.Announcements.Row;
import com.smartcloset.billing.EntitlementService;
import com.smartcloset.image.ProcessingException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * What one person sees (design 4 and 7): audience, time, slot switches and counts, the four frequencies kept per person on the
 * server, the daily popup limit, and the order. Cross-slot de-duplication on one screen is the front end's job. Nothing is written
 * here; reading an announcement or seeing it is reported through {@link AnnouncementEvents}.
 */
@Service
public class AnnouncementDelivery {
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9._+-]{1,40}");
    static final int INBOX_ACTIVE_MAX = 20;

    /** One announcement as an end user gets it. */
    public record Notice(String id, int contentVersion, String level, String title, String summary, String body, String imageUrl, String thumbUrl,
                         Action action, boolean closable, String slot, String frequency, long startsAtMs, long endsAtMs) {}
    /** A list entry or detail: the notice plus whether this person read it and whether it is over. */
    public record InboxNotice(String id, int contentVersion, String level, String title, String summary, String body, String imageUrl, String thumbUrl,
                              Action action, boolean closable, String slot, String frequency, long startsAtMs, long endsAtMs, boolean read, boolean ended) {}
    public record Active(boolean enabled, Map<String, List<?>> slots, int unread, boolean popupToday) {}
    public record PublicNotices(List<Notice> items) {}
    public record InboxPage(List<InboxNotice> items, int page, int size, long total, int unread) {}

    private record Receipt(String id, String slot, int version, Long firstImpressionAtMs, LocalDate lastImpressionDay, Long readAtMs, Long dismissedAtMs) {}

    private final Announcements announcements;
    private final AnnouncementAudience audiences;
    private final EntitlementService entitlements;
    private final JdbcTemplate db;

    public AnnouncementDelivery(Announcements announcements, AnnouncementAudience audiences, EntitlementService entitlements, JdbcTemplate db) {
        this.announcements = announcements; this.audiences = audiences; this.entitlements = entitlements; this.db = db;
    }

    public static String platform(String raw) {
        String value = raw == null ? "" : raw.strip().toUpperCase(java.util.Locale.ROOT);
        return AnnouncementAudience.PLATFORMS.contains(value) ? value : "UNKNOWN";
    }
    public static String version(String raw) { return raw != null && VERSION.matcher(raw).matches() ? raw : null; }

    /** Looks things up only when a condition asks. */
    final class Subject implements AudienceSubject {
        private final String username, platform, webVersion;
        private final long now;
        private Long registered; private boolean registeredRead;
        private Boolean entitled; private boolean entitledRead;

        Subject(String username, String platform, String webVersion, long now) {
            this.username = username; this.platform = AnnouncementDelivery.platform(platform); this.webVersion = AnnouncementDelivery.version(webVersion); this.now = now;
        }
        @Override public boolean signedIn() { return username != null; }
        @Override public String username() { return username; }
        @Override public long nowMs() { return now; }
        @Override public Long registeredAtMs() {
            if (username == null) return null;
            if (!registeredRead) {
                var rows = db.queryForList("SELECT created_at_ms FROM closet_user WHERE username=?", Long.class, username);
                registered = rows.isEmpty() ? null : rows.getFirst();
                registeredRead = true;
            }
            return registered;
        }
        @Override public String platform() { return platform; }
        @Override public String webVersion() { return webVersion; }
        @Override public Boolean entitled() {
            if (!entitlements.enabled()) return null;
            if (!entitledRead) {
                var lift = username == null ? EntitlementService.Lift.NONE : entitlements.lift(username);
                entitled = lift.imageDailyLimit() != null || lift.agentDailyLimit() != null;
                entitledRead = true;
            }
            return entitled;
        }
    }

    Subject subject(String username, String platform, String webVersion) { return new Subject(username, platform, webVersion, announcements.now()); }

    // ---- one person's whole picture ------------------------------------------------------------------------------------------

    public Active active(String username, String platform, String webVersion) {
        requireEnabled();
        var subject = subject(username, platform, webVersion);
        long now = subject.nowMs();
        var snapshot = announcements.snapshot();
        var receipts = receipts(username);
        LocalDate today = LocalDate.now(Announcements.ZONE);
        // 每天的弹窗上限按“条”算（设计 4.1）：今天已经弹过的公告照自己的频率继续弹，只有其他公告让到明天。
        var poppedToday = receipts.values().stream().filter(r -> "POPUP".equals(r.slot()) && today.equals(r.lastImpressionDay())).map(Receipt::id).collect(java.util.stream.Collectors.toSet());
        boolean popupToday = poppedToday.size() >= announcements.properties().popupDailyLimit();

        var slots = new LinkedHashMap<String, List<?>>();
        for (String slot : List.of("POPUP", "TOP_BAR", "TODAY_BANNER", "TRY_BANNER")) {
            var config = snapshot.slots().get(slot);
            var shown = new ArrayList<Notice>();
            if (config != null && config.enabled()) {
                var candidates = new ArrayList<Row>();
                for (Row r : snapshot.rows()) {
                    var placement = r.placement(slot);
                    if (placement == null || !reaches(r, subject, now)) continue;
                    boolean important = "IMPORTANT".equals(r.level());
                    if ("POPUP".equals(slot) && popupToday && !important && !poppedToday.contains(r.id())) continue;
                    String frequency = effective(r, slot, config);
                    if (due(frequency, receipts.get(key(r.id(), slot, r.contentVersion())), today)) candidates.add(r);
                }
                candidates.sort(order());
                int limit = "POPUP".equals(slot) ? 1 : Math.max(1, config.maxItems());
                for (Row r : candidates.stream().limit(limit).toList()) shown.add(notice(r, slot, effective(r, slot, config)));
            }
            slots.put(slot, shown);
        }
        var inbox = inbox(subject, receipts);
        int unread = (int) inbox.stream().filter(i -> !i.read() && !i.ended()).count();
        slots.put("INBOX", inbox.stream().filter(i -> !i.ended()).limit(INBOX_ACTIVE_MAX).toList());
        return new Active(true, slots, unread, popupToday);
    }

    /** The login page's announcement for visitors who are not signed in; frequency is the browser's business. */
    public PublicNotices publicNotices(String slot, String platform, String webVersion) {
        requireEnabled();
        if (!"LOGIN".equals(slot)) return new PublicNotices(List.of());
        var subject = subject(null, platform, webVersion);
        var snapshot = announcements.snapshot();
        var config = snapshot.slots().get("LOGIN");
        if (config == null || !config.enabled()) return new PublicNotices(List.of());
        var candidates = new ArrayList<Row>();
        for (Row r : snapshot.rows()) if (r.placement("LOGIN") != null && reaches(r, subject, subject.nowMs())) candidates.add(r);
        candidates.sort(order());
        return new PublicNotices(candidates.stream().limit(Math.max(1, Math.min(1, config.maxItems()))).map(r -> notice(r, "LOGIN", effective(r, "LOGIN", config))).toList());
    }

    public InboxPage inboxPage(String username, String platform, String webVersion, int page, int size) {
        requireEnabled();
        var subject = subject(username, platform, webVersion);
        var all = inbox(subject, receipts(username));
        int p = Math.max(1, page), n = Math.clamp(size, 1, 50);
        int from = (int) Math.min((long) (p - 1) * n, all.size());
        int unread = (int) all.stream().filter(i -> !i.read() && !i.ended()).count();
        return new InboxPage(all.subList(from, Math.min(all.size(), from + n)), p, n, all.size(), unread);
    }

    public InboxNotice detail(String username, String platform, String webVersion, String id) {
        requireEnabled();
        var subject = subject(username, platform, webVersion);
        long now = subject.nowMs();
        var snapshot = announcements.snapshot();
        Row row = snapshot.rows().stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
        if (row == null) throw notFound();
        var receipts = receipts(username);
        var inInbox = inbox(subject, receipts).stream().filter(i -> i.id().equals(id)).findFirst();
        if (inInbox.isPresent()) return inInbox.get();
        boolean placed = row.placements().stream().anyMatch(p -> !"LOGIN".equals(p.slot()) && !"INBOX".equals(p.slot())
                && snapshot.slots().get(p.slot()) != null && snapshot.slots().get(p.slot()).enabled());
        if (!placed || !reaches(row, subject, now)) throw notFound();
        return inboxNotice(row, receipts, now);
    }

    /** Whether a person may fetch this announcement's picture: live and scheduled ones are public, the rest need it to be on their list. */
    boolean pictureVisible(Row row, String username, long now) {
        if (row.live(now) || "PUBLISHED".equals(row.publishState()) && now < row.startsAtMs()) return true;
        if (username == null) return false;
        if ("TESTING".equals(row.publishState())) return now < row.endsAtMs() && audiences.isTester(row.audience(), username);
        return kept(row, now);
    }

    // ---- building blocks ----------------------------------------------------------------------------------------------------

    /** Currently aimed at this person (any slot): published and in its window with a matching audience, or testing and the person is a tester. */
    boolean reaches(Row r, Subject subject, long now) {
        return switch (r.publishState()) {
            case "PUBLISHED" -> r.live(now) && audiences.matches(r.audience(), subject);
            case "TESTING" -> subject.signedIn() && now < r.endsAtMs() && audiences.isTester(r.audience(), subject.username());
            default -> false;
        };
    }

    /** Over (ended or withdrawn) but still on the list: within the keep days, and it had started. */
    boolean kept(Row r, long now) {
        long keep = announcements.properties().inboxKeepDays() * Announcements.DAY;
        if ("PUBLISHED".equals(r.publishState())) return now >= r.endsAtMs() && now < r.endsAtMs() + keep;
        if ("WITHDRAWN".equals(r.publishState())) return r.publishedAtMs() != null && r.startsAtMs() <= r.updatedAtMs() && now < r.updatedAtMs() + keep;
        return false;
    }

    /** On this person's announcement list right now (live and aimed at them, or over but recently and still theirs). */
    boolean listed(Row r, Subject subject, long now) {
        return r.placement("INBOX") != null && !r.hideInInbox() && (reaches(r, subject, now) || kept(r, now) && audiences.matches(r.audience(), subject));
    }

    private boolean ended(Row r, long now) { return "WITHDRAWN".equals(r.publishState()) || now >= r.endsAtMs(); }

    /** This person's announcement list: live ones first, then the recently ended; read state from any slot, by content version. */
    private List<InboxNotice> inbox(Subject subject, Map<String, Receipt> receipts) {
        long now = subject.nowMs();
        var snapshot = announcements.snapshot();
        var config = snapshot.slots().get("INBOX");
        if (config == null || !config.enabled()) return List.of();
        var rows = new ArrayList<Row>();
        for (Row r : snapshot.rows()) {
            if (listed(r, subject, now)) rows.add(r);
        }
        rows.sort(Comparator.comparing((Row r) -> ended(r, now)).thenComparing(order()));
        return rows.stream().map(r -> inboxNotice(r, receipts, now)).toList();
    }

    private InboxNotice inboxNotice(Row r, Map<String, Receipt> receipts, long now) {
        boolean read = receipts.values().stream().anyMatch(x -> x.id().equals(r.id()) && x.version() == r.contentVersion() && x.readAtMs() != null);
        var n = notice(r, "INBOX", null);
        return new InboxNotice(n.id(), n.contentVersion(), n.level(), n.title(), n.summary(), n.body(), n.imageUrl(), n.thumbUrl(), n.action(), n.closable(),
                n.slot(), n.frequency(), n.startsAtMs(), n.endsAtMs(), read, ended(r, now));
    }

    private static boolean due(String frequency, Receipt receipt, LocalDate today) {
        return switch (frequency) {
            case "ONCE" -> receipt == null || receipt.firstImpressionAtMs() == null;
            case "DAILY" -> receipt == null || !today.equals(receipt.lastImpressionDay());
            case "UNTIL_CLOSED" -> receipt == null || receipt.dismissedAtMs() == null;
            default -> true;
        };
    }

    /** Important first, then the heavier weight, then the newer start. */
    private static Comparator<Row> order() {
        return Comparator.comparing((Row r) -> !"IMPORTANT".equals(r.level())).thenComparing(Comparator.comparingInt(Row::weight).reversed())
                .thenComparing(Comparator.comparingLong(Row::startsAtMs).reversed()).thenComparing(Row::id);
    }

    /** The frequency in force for an announcement in a slot: important popups only once, else its own, else the slot default. */
    private static String effective(Row r, String slot, Announcements.SlotRow config) {
        if ("INBOX".equals(slot)) return null;
        if ("POPUP".equals(slot) && "IMPORTANT".equals(r.level())) return "ONCE";
        var placement = r.placement(slot);
        return placement != null && placement.frequency() != null ? placement.frequency() : config.defaultFrequency();
    }

    private static Notice notice(Row r, String slot, String frequency) {
        String v = "?v=" + r.contentVersion();
        return new Notice(r.id(), r.contentVersion(), r.level(), r.title(), r.summary(), r.body(),
                r.imageKey() == null ? null : "/api/announcements/" + r.id() + "/image" + v, r.thumbKey() == null ? null : "/api/announcements/" + r.id() + "/thumb" + v,
                r.action(), r.closable(), slot, frequency, r.startsAtMs(), r.endsAtMs());
    }

    static String key(String id, String slot, int version) { return id + "|" + slot + "|" + version; }

    private Map<String, Receipt> receipts(String username) {
        var out = new HashMap<String, Receipt>();
        if (username == null) return out;
        db.query("SELECT announcement_id,slot_key,content_version,first_impression_at_ms,last_impression_day,read_at_ms,dismissed_at_ms FROM announcement_receipt WHERE owner_username=?",
                rs -> {
                    Long first = rs.getLong(4); if (rs.wasNull()) first = null;
                    var day = rs.getDate(5);
                    Long read = rs.getLong(6); if (rs.wasNull()) read = null;
                    Long dismissed = rs.getLong(7); if (rs.wasNull()) dismissed = null;
                    out.put(key(rs.getString(1), rs.getString(2), rs.getInt(3)), new Receipt(rs.getString(1), rs.getString(2), rs.getInt(3), first,
                            day == null ? null : day.toLocalDate(), read, dismissed));
                }, username);
        return out;
    }

    void requireEnabled() {
        if (!announcements.enabled()) throw new ProcessingException(HttpStatus.NOT_FOUND, "ANNOUNCEMENTS_DISABLED", "公告暂未开放。");
    }
    private static ProcessingException notFound() { return new ProcessingException(HttpStatus.NOT_FOUND, "ANNOUNCEMENT_NOT_FOUND", "没有找到这条公告。"); }
}
