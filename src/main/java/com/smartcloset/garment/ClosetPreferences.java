package com.smartcloset.garment;

import com.smartcloset.persistence.SqlDialect;
import com.smartcloset.image.ProcessingException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Per-account closet display preferences (V54). Issue #197: the name shown for 种草 (WANTED) garments; it is only a
 * label for the closet, notifications and the assistant's wording, never part of recommendations or model input.
 * V95 (docs/design/2026-12-02-账号偏好：打开页与衣柜展示方式设计.md): the page opened after sign-in, the last page left
 * (only kept while the start page is "last") and the wardrobe layout. They only steer the interface, so they never reach
 * recommendations, models, analytics or management exports. V96: the wardrobe's sort and filters (no search text, picture,
 * page or scroll position), normalized here and kept as JSON.
 */
@Service
public class ClosetPreferences {
    public static final String DEFAULT_WANTED_LABEL = "种草";
    public static final int MAX_LABEL = 6;
    public static final String DEFAULT_START_PAGE = "today";
    public static final String DEFAULT_WARDROBE_LAYOUT = "grid";
    static final Set<String> START_PAGES = Set.of("today", "wardrobe", "outfits", "try", "settings", "last");
    static final Set<String> WARDROBE_LAYOUTS = Set.of("grid", "rack");
    /** In-app pages worth reopening; sign-in, admin, the camera and one-off flows are left out. No query string. */
    static final Pattern LAST_PAGE = Pattern.compile(
            "/(today|wardrobe|outfits|try|fitting|try/album|inspirations|collections|settings|trash|pending|tasks|help|vip"
                    + "|(garment|outfits|inspirations|collections)/[A-Za-z0-9-]{1,64})");
    static final Set<String> OWNERSHIPS = Set.of("ALL", "OWNED", "WANTED");
    static final Set<String> IMAGE_STYLES = Set.of("ALL", "PHOTO", "ILLUSTRATION", "SKETCH", "OTHER");
    static final int MAX_FILTER_VALUES = 10;
    static final int MAX_FILTER_TEXT = 30;
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    public record View(String wantedLabel, String defaultWantedLabel, boolean customized, boolean analyticsOptOut,
                       String startPage, String lastPage, String wardrobeLayout, Map<String, Object> wardrobeView) {}

    private record Row(String wantedLabel, boolean analyticsOptOut, String startPage, String lastPage, String wardrobeLayout, String wardrobeView) {}

    private final JdbcTemplate db;
    public ClosetPreferences(JdbcTemplate db) { this.db = db; }

    public String wantedLabel(String owner) {
        if (owner == null) return DEFAULT_WANTED_LABEL;
        var saved = db.query("SELECT wanted_label FROM closet_preference WHERE owner_username=?", (r, n) -> r.getString(1), owner);
        return saved.isEmpty() || saved.getFirst() == null || saved.getFirst().isBlank() ? DEFAULT_WANTED_LABEL : saved.getFirst();
    }

    public boolean analyticsOptOut(String owner) {
        if (owner == null) return false;
        return db.query("SELECT analytics_opt_out FROM closet_preference WHERE owner_username=?",
                (r, n) -> r.getBoolean(1), owner).stream().findFirst().orElse(false);
    }

    public View get(String owner) {
        Row row = owner == null ? null : db.query(
                "SELECT wanted_label,analytics_opt_out,start_page,last_page,wardrobe_layout,wardrobe_view FROM closet_preference WHERE owner_username=?",
                (r, n) -> new Row(r.getString(1), r.getBoolean(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6)), owner)
                .stream().findFirst().orElse(null);
        String label = row == null || row.wantedLabel() == null || row.wantedLabel().isBlank() ? DEFAULT_WANTED_LABEL : row.wantedLabel();
        String start = row == null || row.startPage() == null || !START_PAGES.contains(row.startPage()) ? DEFAULT_START_PAGE : row.startPage();
        String layout = row == null || row.wardrobeLayout() == null || !WARDROBE_LAYOUTS.contains(row.wardrobeLayout()) ? DEFAULT_WARDROBE_LAYOUT : row.wardrobeLayout();
        String last = "last".equals(start) && row.lastPage() != null && LAST_PAGE.matcher(row.lastPage()).matches() ? row.lastPage() : null;
        return new View(label, DEFAULT_WANTED_LABEL, !label.equals(DEFAULT_WANTED_LABEL), row != null && row.analyticsOptOut(),
                start, last, layout, row == null ? null : storedView(row.wardrobeView()));
    }

    /**
     * Only keys present in the patch change. A blank or null wantedLabel restores the default, as does a null startPage
     * or wardrobeLayout. lastPage is ignored unless the start page is "last"; leaving "last" forgets it. wardrobeView is
     * replaced as a whole (null forgets it).
     */
    @Transactional
    public View update(String owner, Map<String, Object> patch) {
        if (patch == null) return get(owner);
        var columns = new LinkedHashMap<String, Object>();
        if (patch.containsKey("wantedLabel")) columns.put("wanted_label", storedLabel(patch.get("wantedLabel")));
        if (patch.containsKey("analyticsOptOut")) {
            if (!(patch.get("analyticsOptOut") instanceof Boolean optOut)) throw ProcessingException.invalid("analyticsOptOut 必须是布尔值。");
            columns.put("analytics_opt_out", optOut);
        }
        String start = null;
        if (patch.containsKey("startPage")) {
            start = choice(patch.get("startPage"), START_PAGES, "startPage");
            columns.put("start_page", start == null || start.equals(DEFAULT_START_PAGE) ? null : start);
            if (!"last".equals(start)) columns.put("last_page", null);
        }
        if (patch.containsKey("wardrobeLayout")) {
            String layout = choice(patch.get("wardrobeLayout"), WARDROBE_LAYOUTS, "wardrobeLayout");
            columns.put("wardrobe_layout", layout == null || layout.equals(DEFAULT_WARDROBE_LAYOUT) ? null : layout);
        }
        if (patch.containsKey("wardrobeView")) {
            Object raw = patch.get("wardrobeView");
            if (raw != null && !(raw instanceof Map<?, ?>)) throw ProcessingException.invalid("wardrobeView 必须是对象。");
            columns.put("wardrobe_view", raw == null ? null : JSON.writeValueAsString(normalizedView((Map<?, ?>) raw)));
        }
        if (patch.containsKey("lastPage")) {
            Object raw = patch.get("lastPage");
            if (!(raw instanceof String page) || !LAST_PAGE.matcher(page).matches()) throw ProcessingException.invalid("lastPage 不是可以记住的页面。");
            boolean remembering = start != null ? "last".equals(start) : "last".equals(get(owner).startPage());
            if (remembering) columns.put("last_page", page);
        }
        if (columns.isEmpty()) return get(owner);
        var names = new ArrayList<String>(List.of("owner_username"));
        var values = new ArrayList<Object>(List.of(owner));
        columns.forEach((name, value) -> { names.add(name); values.add(value); });
        names.add("updated_at_ms"); values.add(System.currentTimeMillis());
        db.update(SqlDialect.of(db).upsert("closet_preference", "owner_username", String.join(",", names)), values.toArray());
        return get(owner);
    }

    /** Known keys only, each checked; anything unknown is dropped so an older server ignores newer fields. */
    static Map<String, Object> normalizedView(Map<?, ?> raw) {
        var view = new LinkedHashMap<String, Object>();
        Object sort = raw.get("sort");
        if (sort != null) {
            if (!(sort instanceof String value) || !GarmentRepository.CLOSET_SORTS.contains(value)) throw ProcessingException.invalid("wardrobeView.sort 不是可用的排序。");
            view.put("sort", value);
        }
        Object ownership = raw.get("ownership");
        if (ownership != null) {
            if (!(ownership instanceof String value) || !OWNERSHIPS.contains(value)) throw ProcessingException.invalid("wardrobeView.ownership 只能是 ALL、OWNED、WANTED。");
            view.put("ownership", value);
        }
        for (String key : List.of("category", "color", "season")) {
            Object values = raw.get(key);
            if (values == null) continue;
            if (!(values instanceof List<?> list) || list.size() > MAX_FILTER_VALUES) throw ProcessingException.invalid("wardrobeView." + key + " 最多 " + MAX_FILTER_VALUES + " 项。");
            var clean = new ArrayList<String>();
            for (Object value : list) { String text = filterText(value, key); if (!text.isEmpty() && !clean.contains(text)) clean.add(text); }
            if (!clean.isEmpty()) view.put(key, clean);
        }
        Object style = raw.get("imageStyle");
        if (style != null && !"".equals(style)) {
            if (!(style instanceof String value) || !IMAGE_STYLES.contains(value)) throw ProcessingException.invalid("wardrobeView.imageStyle 不是可用的图片风格。");
            view.put("imageStyle", value);
        }
        Object tag = raw.get("tag");
        if (tag != null) { String text = filterText(tag, "tag"); if (!text.isEmpty()) view.put("tag", text); }
        return view;
    }

    private static String filterText(Object raw, String key) {
        if (!(raw instanceof String value)) throw ProcessingException.invalid("wardrobeView." + key + " 必须是文字。");
        String text = value.strip();
        if (text.codePointCount(0, text.length()) > MAX_FILTER_TEXT || text.chars().anyMatch(Character::isISOControl) || text.matches(".*[<>\"'`\\\\].*"))
            throw ProcessingException.invalid("wardrobeView." + key + " 含有不支持的内容。");
        return text;
    }

    /** A stored value that no longer parses or validates is treated as never set. */
    private static Map<String, Object> storedView(String json) {
        if (json == null || json.isBlank()) return null;
        try { return normalizedView(JSON.readValue(json, Map.class)); } catch (RuntimeException broken) { return null; }
    }

    private static String choice(Object raw, Set<String> allowed, String field) {
        if (raw == null) return null;
        if (!(raw instanceof String value) || !allowed.contains(value)) throw ProcessingException.invalid(field + " 只能是 " + String.join("、", new TreeSet<>(allowed)) + "。");
        return value;
    }

    private static String storedLabel(Object raw) {
        if (raw != null && !(raw instanceof String)) throw ProcessingException.invalid("wantedLabel 必须是文字。");
        String label = raw == null ? "" : ((String) raw).strip();
        if (label.codePointCount(0, label.length()) > MAX_LABEL) throw ProcessingException.invalid("名称最多 " + MAX_LABEL + " 个字。");
        if (label.chars().anyMatch(Character::isISOControl) || label.matches(".*[<>\"'`\\\\].*")) throw ProcessingException.invalid("名称不能包含特殊符号。");
        return label.isEmpty() || label.equals(DEFAULT_WANTED_LABEL) ? null : label;
    }
}
