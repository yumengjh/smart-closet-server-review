package com.smartcloset.garment;

import com.smartcloset.image.ProcessingException;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Per-account closet display preferences (V54). Issue #197: the name shown for 种草 (WANTED) garments; it is only a
 * label for the closet, notifications and the assistant's wording, never part of recommendations or model input.
 */
@Service
public class ClosetPreferences {
    public static final String DEFAULT_WANTED_LABEL = "种草";
    public static final int MAX_LABEL = 6;
    public record View(String wantedLabel, String defaultWantedLabel, boolean customized) {}

    private final JdbcTemplate db;
    public ClosetPreferences(JdbcTemplate db) { this.db = db; }

    public String wantedLabel(String owner) {
        if (owner == null) return DEFAULT_WANTED_LABEL;
        var saved = db.query("SELECT wanted_label FROM closet_preference WHERE owner_username=?", (r, n) -> r.getString(1), owner);
        return saved.isEmpty() || saved.getFirst() == null || saved.getFirst().isBlank() ? DEFAULT_WANTED_LABEL : saved.getFirst();
    }

    public View get(String owner) {
        String label = wantedLabel(owner);
        return new View(label, DEFAULT_WANTED_LABEL, !label.equals(DEFAULT_WANTED_LABEL));
    }

    /** {@code wantedLabel}: 1 to 6 characters; blank or null restores the default. Only keys present in the patch change. */
    public View update(String owner, Map<String, Object> patch) {
        if (patch == null || !patch.containsKey("wantedLabel")) return get(owner);
        Object raw = patch.get("wantedLabel");
        if (raw != null && !(raw instanceof String)) throw ProcessingException.invalid("wantedLabel 必须是文字。");
        String label = raw == null ? "" : ((String) raw).strip();
        if (label.codePointCount(0, label.length()) > MAX_LABEL) throw ProcessingException.invalid("名称最多 " + MAX_LABEL + " 个字。");
        if (label.chars().anyMatch(Character::isISOControl) || label.matches(".*[<>\"'`\\\\].*")) throw ProcessingException.invalid("名称不能包含特殊符号。");
        String stored = label.isEmpty() || label.equals(DEFAULT_WANTED_LABEL) ? null : label;
        db.update("MERGE INTO closet_preference(owner_username,wanted_label,updated_at_ms) KEY(owner_username) VALUES(?,?,?)", owner, stored, System.currentTimeMillis());
        return get(owner);
    }
}
