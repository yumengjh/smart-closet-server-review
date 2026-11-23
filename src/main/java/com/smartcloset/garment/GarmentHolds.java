package com.smartcloset.garment;

import com.smartcloset.image.ProcessingException;
import java.time.LocalDate;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GarmentHolds {
    public enum Status {
        NONE(""), LAUNDRY("在洗"), REPAIR("送修"), LENT("借出"), STORED("收纳");

        private final String label;

        Status(String label) { this.label = label; }

        public String label() { return label; }

        static Status effective(String stored, LocalDate until, LocalDate day) {
            return stored == null || (until != null && until.isBefore(day)) ? NONE : valueOf(stored);
        }
    }

    private final JdbcTemplate jdbc;

    public GarmentHolds(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Map<String, Status> active(String owner, LocalDate day) {
        return jdbc.query("""
                SELECT m.garment_id,m.hold_status FROM garment_user_mark m
                JOIN garment g ON g.id=m.garment_id AND g.owner_username=m.owner_username
                WHERE m.owner_username=? AND g.closet_status='ACTIVE' AND m.hold_status<>'NONE'
                  AND (m.hold_until IS NULL OR m.hold_until>=?)
                """, rs -> {
            if (!rs.next()) return Map.of();
            var held = new HashMap<String, Status>();
            do {
                held.put(rs.getString(1), Status.valueOf(rs.getString(2)));
            } while (rs.next());
            return Collections.unmodifiableMap(held);
        }, owner, day);
    }

    @Transactional
    public void update(String owner, UUID id, Status status, LocalDate until, LocalDate day) {
        String key = id.toString();
        // Use the same lock order as mark replacement, ownership changes and permanent deletion.
        var states = jdbc.query("SELECT closet_status FROM garment WHERE id=? AND owner_username=? FOR UPDATE",
                (rs, n) -> rs.getString(1), key, owner);
        if (states.isEmpty()) throw new ProcessingException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "没有找到该内容。");
        switch (states.getFirst()) {
            case "WANTED" -> throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "种草衣物不能设置临时状态。");
            case "TRASHED" -> throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "回收站中的衣物不能设置临时状态。");
        }
        LocalDate end = switch (status) {
            case NONE -> null;
            case LAUNDRY -> until == null ? day.plusDays(3) : until;
            default -> until;
        };
        jdbc.update("""
                MERGE INTO garment_user_mark(garment_id,owner_username,hold_status,hold_until,updated_at_ms)
                KEY(garment_id) VALUES(?,?,?,?,?)
                """, key, owner, status.name(), end, System.currentTimeMillis());
    }
}
