package com.smartcloset.garment;

import com.smartcloset.garment.GarmentHolds.Status;
import com.smartcloset.image.ProcessingException;
import com.smartcloset.recommend.Intent;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class GarmentMarkService {
    private static final int MAX_BATCH_SIZE = 200;
    private static final Pattern TAG_EDGE_WHITESPACE = Pattern.compile("^[\\s\uFEFF]+|[\\s\uFEFF]+$", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern ISO_DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

    public record Mark(UUID garmentId, List<String> tags, String note, Long purchasePriceMinor, String purchaseCurrency,
                       String purchaseDate, int wearCount, String lastWornOn, Long updatedAt,
                       Status holdStatus, String holdUntil, boolean holdActive) {}
    public record GarmentTags(UUID garmentId, List<String> tags, Status holdStatus) {}
    public record TagCount(String name, int count) {}
    private record Values(List<String> tags, String note, Long price, String currency, LocalDate date, Long updatedAt,
                          String holdStatus, LocalDate holdUntil) {}
    private record Wear(int count, LocalDate lastWornOn) {}
    private static final Values EMPTY = new Values(List.of(), null, null, null, null, null, null, null);

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final GarmentHolds holds;
    private final TransactionTemplate tx;

    public GarmentMarkService(JdbcTemplate jdbc, ObjectMapper json, GarmentHolds holds, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.json = json;
        this.holds = holds;
        this.tx = new TransactionTemplate(manager);
    }

    public Mark get(String owner, UUID id) {
        return mark(owner, id, readValues(owner, id), LocalDate.now(Intent.BUSINESS_ZONE));
    }

    private Values readValues(String owner, UUID id) {
        var rows = jdbc.query("""
                SELECT m.tags_json,m.note,m.purchase_price_minor,m.purchase_currency,m.purchase_date,m.updated_at_ms,
                       m.hold_status,m.hold_until
                FROM garment g LEFT JOIN garment_user_mark m ON m.garment_id=g.id AND m.owner_username=g.owner_username
                WHERE g.id=? AND g.owner_username=?
                """, (rs, n) -> {
            String tags = rs.getString(1);
            if (tags == null) return EMPTY;
            return new Values(readTags(tags), rs.getString(2), rs.getObject(3, Long.class), rs.getString(4),
                    rs.getObject(5, LocalDate.class), rs.getObject(6, Long.class), rs.getString(7), rs.getObject(8, LocalDate.class));
        }, id.toString(), owner);
        if (rows.isEmpty()) throw notFound();
        return rows.getFirst();
    }

    public Mark replace(String owner, UUID id, JsonNode body) {
        Values values = tx.execute(status -> {
            // The same garment row is locked by ownership changes and permanent deletion.
            var states = jdbc.query("SELECT closet_status,restore_status FROM garment WHERE id=? AND owner_username=? FOR UPDATE",
                    (rs, n) -> "TRASHED".equals(rs.getString(1)) ? rs.getString(2) : rs.getString(1), id.toString(), owner);
            if (states.isEmpty()) throw notFound();
            var next = replacement(body, GarmentRepository.WANTED.equals(states.getFirst()));
            jdbc.update("""
                    MERGE INTO garment_user_mark(garment_id,owner_username,tags_json,note,purchase_price_minor,purchase_currency,purchase_date,updated_at_ms)
                    KEY(garment_id) VALUES(?,?,?,?,?,?,?,?)
                    """, id.toString(), owner, json.writeValueAsString(next.tags()), next.note(), next.price(), next.currency(), next.date(), next.updatedAt());
            return jdbc.queryForObject("SELECT hold_status,hold_until FROM garment_user_mark WHERE garment_id=? AND owner_username=?",
                    (rs, n) -> new Values(next.tags(), next.note(), next.price(), next.currency(), next.date(), next.updatedAt(),
                            rs.getString(1), rs.getObject(2, LocalDate.class)), id.toString(), owner);
        });
        return mark(owner, id, values, LocalDate.now(Intent.BUSINESS_ZONE));
    }

    public Mark updateHold(String owner, UUID id, JsonNode body) {
        if (body == null || !body.isObject()) throw invalid("临时状态须为 JSON 对象。");
        String rawStatus = text(body, "status");
        if (rawStatus == null) throw invalid("请指定临时状态。");
        Status state;
        try {
            state = Status.valueOf(rawStatus);
        } catch (IllegalArgumentException e) {
            throw invalid("临时状态须为 NONE、LAUNDRY、REPAIR、LENT 或 STORED。");
        }
        String rawUntil = text(body, "until");
        LocalDate until = rawUntil == null ? null : parseDate(rawUntil, "临时状态截止日期");
        LocalDate today = LocalDate.now(Intent.BUSINESS_ZONE);
        Values values = tx.execute(status -> {
            holds.update(owner, id, state, until, today);
            return readValues(owner, id);
        });
        return mark(owner, id, values, today);
    }

    public List<GarmentTags> batch(String owner, String ids) {
        if (ids.isBlank()) return List.of();
        var tokens = ids.split(",", MAX_BATCH_SIZE + 1);
        if (tokens.length > MAX_BATCH_SIZE) throw invalid("一次最多查询 200 件衣物的标签。");
        var keys = new LinkedHashSet<String>();
        for (String token : tokens) {
            String value = token.strip();
            UUID id;
            try {
                id = UUID.fromString(value);
            } catch (IllegalArgumentException e) {
                throw invalid("ids 中的衣物 ID 无效。");
            }
            if (!id.toString().equalsIgnoreCase(value)) throw invalid("ids 中的衣物 ID 无效。");
            keys.add(id.toString());
        }
        var args = new ArrayList<>(keys);
        args.add(owner);
        var found = new HashMap<String, GarmentTags>();
        String placeholders = String.join(",", Collections.nCopies(keys.size(), "?"));
        LocalDate today = LocalDate.now(Intent.BUSINESS_ZONE);
        jdbc.query("""
                SELECT g.id,m.tags_json,m.hold_status,m.hold_until FROM garment g
                LEFT JOIN garment_user_mark m ON m.garment_id=g.id AND m.owner_username=g.owner_username
                WHERE g.id IN (%s) AND g.owner_username=?
                """.formatted(placeholders), rs -> {
            String id = rs.getString(1);
            Status holdStatus = Status.effective(rs.getString(3), rs.getObject(4, LocalDate.class), today);
            found.put(id, new GarmentTags(UUID.fromString(id), readTags(rs.getString(2)), holdStatus));
        }, args.toArray());
        return keys.stream().map(found::get).filter(Objects::nonNull).toList();
    }

    public List<TagCount> tags(String owner) {
        var counts = new HashMap<String, Integer>();
        jdbc.query("""
                SELECT m.tags_json FROM garment_user_mark m
                JOIN garment g ON g.id=m.garment_id AND g.owner_username=m.owner_username
                WHERE m.owner_username=? AND g.closet_status IN ('ACTIVE','WANTED')
                """, rs -> {
            for (JsonNode tag : json.readTree(rs.getString(1))) counts.merge(tag.asText(), 1, Integer::sum);
        }, owner);
        return counts.entrySet().stream().map(e -> new TagCount(e.getKey(), e.getValue()))
                .sorted(Comparator.comparingInt(TagCount::count).reversed().thenComparing(TagCount::name)).toList();
    }

    private Mark mark(String owner, UUID id, Values values, LocalDate today) {
        String key = id.toString();
        Wear wear = jdbc.query("SELECT garment_ids_json,worn_on FROM wear_log WHERE owner_username=? ORDER BY worn_on DESC", rs -> {
            int count = 0;
            LocalDate last = null;
            while (rs.next()) {
                if (contains(json.readTree(rs.getString(1)), key)) {
                    if (last == null) last = rs.getObject(2, LocalDate.class);
                    count++;
                }
            }
            return new Wear(count, last);
        }, owner);
        Status holdStatus = Status.effective(values.holdStatus(), values.holdUntil(), today);
        return new Mark(id, values.tags(), values.note(), values.price(), values.currency(),
                dateString(values.date()), wear.count(), dateString(wear.lastWornOn()), values.updatedAt(),
                holdStatus, dateString(values.holdUntil()), holdStatus != Status.NONE);
    }

    private static Values replacement(JsonNode body, boolean wanted) {
        if (body == null || !body.isObject()) throw invalid("衣物标记须为 JSON 对象。");
        var tags = new LinkedHashSet<String>();
        var rawTags = body.get("tags");
        if (rawTags != null && !rawTags.isNull()) {
            if (!rawTags.isArray()) throw invalid("标签须为字符串列表。");
            for (var raw : rawTags) {
                if (!raw.isString()) throw invalid("标签须为字符串。");
                String tag = normalizeTag(raw.asText());
                if (tag.isEmpty() || tag.codePointCount(0, tag.length()) > 8) throw invalid("标签须为 1 到 8 字。");
                tags.add(tag);
                if (tags.size() > 6) throw invalid("每件衣物最多可加 6 个标签。");
            }
        }
        String note = text(body, "note");
        if (note != null && note.length() > 100) throw invalid("穿着备注不能超过 100 字。");
        var rawPrice = body.get("purchasePriceMinor");
        Long price = null;
        if (rawPrice != null && !rawPrice.isNull()) {
            if (!rawPrice.isIntegralNumber() || !rawPrice.canConvertToLong() || rawPrice.asLong() < 0)
                throw invalid("购买价格须为非负整数（分）。");
            price = rawPrice.asLong();
        }
        String rawDate = text(body, "purchaseDate");
        if (wanted && (price != null || rawDate != null)) throw invalid("种草衣物不能填写购买价格或日期。");
        String currency = text(body, "purchaseCurrency");
        if (currency != null) {
            currency = currency.strip().toUpperCase(Locale.ROOT);
            if (!currency.matches("[A-Z]{3}")) throw invalid("币种须为三位字母代码。");
        }
        LocalDate date = null;
        if (rawDate != null) {
            date = parseDate(rawDate, "购买日期");
            if (date.isAfter(LocalDate.now(Intent.BUSINESS_ZONE))) throw invalid("购买日期不能晚于今天。");
        }
        if (wanted) currency = null;
        else if (price != null && currency == null) currency = "CNY";
        return new Values(List.copyOf(tags), note, price, currency, date, System.currentTimeMillis(), null, null);
    }
    private List<String> readTags(String stored) {
        if (stored == null) return List.of();
        if ("[]".equals(stored)) return List.of();
        var tags = new ArrayList<String>();
        for (var node : json.readTree(stored)) tags.add(node.asText());
        return List.copyOf(tags);
    }

    static String normalizeTag(String tag) { return TAG_EDGE_WHITESPACE.matcher(tag).replaceAll(""); }

    static boolean contains(JsonNode values, String name) {
        for (var value : values) {
            if (value.isString() && name.equals(value.asText())) return true;
        }
        return false;
    }

    private static String text(JsonNode body, String name) {
        var value = body.get(name);
        if (value == null || value.isNull()) return null;
        if (!value.isString()) throw invalid(name + " 须为字符串。");
        return value.asText();
    }

    private static LocalDate parseDate(String raw, String label) {
        if (!ISO_DATE.matcher(raw).matches()) throw invalid(label + "须为 YYYY-MM-DD。");
        try {
            return LocalDate.parse(raw);
        } catch (DateTimeParseException e) {
            throw invalid(label + "须为有效的 YYYY-MM-DD 日期。");
        }
    }

    private static String dateString(LocalDate date) { return date == null ? null : date.toString(); }

    private static ProcessingException notFound() {
        return new ProcessingException(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", "没有找到该内容。");
    }

    private static ProcessingException invalid(String message) {
        return new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", message);
    }
}
