package com.smartcloset.garment;

import com.smartcloset.persistence.SqlDialect;
import com.smartcloset.image.ProcessingException;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Per-account closet display preferences (V54). Issue #197: the name shown for 种草 (WANTED) garments; it is only a
 * label for the closet, notifications and the assistant's wording, never part of recommendations or model input.
 */
@Service
public class ClosetPreferences {
    public static final String DEFAULT_WANTED_LABEL = "种草";
    public static final int MAX_LABEL = 6;
    public record View(String wantedLabel, String defaultWantedLabel, boolean customized, boolean analyticsOptOut) {}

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
        String label = wantedLabel(owner);
        return new View(label, DEFAULT_WANTED_LABEL, !label.equals(DEFAULT_WANTED_LABEL), analyticsOptOut(owner));
    }

    /** Only keys present in the patch change. A blank or null wantedLabel restores the default. */
    @Transactional
    public View update(String owner, Map<String, Object> patch) {
        if (patch == null) return get(owner);
        boolean changeLabel = patch.containsKey("wantedLabel");
        boolean changeAnalytics = patch.containsKey("analyticsOptOut");
        Object optOut = patch.get("analyticsOptOut");
        if (changeAnalytics && !(optOut instanceof Boolean)) throw ProcessingException.invalid("analyticsOptOut 必须是布尔值。");
        String label = changeLabel ? storedLabel(patch.get("wantedLabel")) : null;
        long now = System.currentTimeMillis();
        if (changeLabel && changeAnalytics) {
            db.update(SqlDialect.of(db).upsert("closet_preference", "owner_username", "owner_username,wanted_label,analytics_opt_out,updated_at_ms"),
                    owner, label, optOut, now);
        } else if (changeLabel) {
            db.update(SqlDialect.of(db).upsert("closet_preference", "owner_username", "owner_username,wanted_label,updated_at_ms"), owner, label, now);
        } else if (changeAnalytics) {
            db.update(SqlDialect.of(db).upsert("closet_preference", "owner_username", "owner_username,analytics_opt_out,updated_at_ms"), owner, optOut, now);
        }
        return get(owner);
    }

    private static String storedLabel(Object raw) {
        if (raw != null && !(raw instanceof String)) throw ProcessingException.invalid("wantedLabel 必须是文字。");
        String label = raw == null ? "" : ((String) raw).strip();
        if (label.codePointCount(0, label.length()) > MAX_LABEL) throw ProcessingException.invalid("名称最多 " + MAX_LABEL + " 个字。");
        if (label.chars().anyMatch(Character::isISOControl) || label.matches(".*[<>\"'`\\\\].*")) throw ProcessingException.invalid("名称不能包含特殊符号。");
        return label.isEmpty() || label.equals(DEFAULT_WANTED_LABEL) ? null : label;
    }
}
