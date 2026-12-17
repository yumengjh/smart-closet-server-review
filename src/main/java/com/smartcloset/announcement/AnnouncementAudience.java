package com.smartcloset.announcement;

import com.smartcloset.image.ProcessingException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Audience of an announcement (design 4.5): a versioned list of conditions that must all hold, plus a tester list. Each condition type
 * is one {@link AudienceCondition}. An unknown type is refused on save and simply does not match on read (better to show too few than
 * too many). Profile conditions (gender, age, body, city, style) do not exist and are not offered: a new need, to be confirmed first.
 */
@Component
public class AnnouncementAudience {
    public static final int VERSION = 1, MAX_TESTERS = 20, MAX_CONDITIONS = 10;
    public static final List<String> PLATFORMS = List.of("MOBILE", "DESKTOP", "PWA", "APP");
    private static final Pattern VERSION_TEXT = Pattern.compile("[0-9]+(\\.[0-9]+){0,3}");
    private static final Pattern VERSION_PREFIX = Pattern.compile("^[vV]?([0-9]+(?:\\.[0-9]+)*)");
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** The stored audience: {@code {"v":1,"all":[...],"testers":[...]}}. */
    public record Audience(Integer v, List<JsonNode> all, List<String> testers) {
        public static Audience empty() { return new Audience(VERSION, List.of(), List.of()); }
        public List<JsonNode> conditions() { return all == null ? List.of() : all; }
        public List<String> testerNames() { return testers == null ? List.of() : testers; }
    }

    private final Map<String, AudienceCondition> registry = new LinkedHashMap<>();

    public AnnouncementAudience() {
        for (AudienceCondition c : List.of(new SignedIn(), new RegisteredDays(), new Platform(), new MinWebVersion(), new Entitled()))
            registry.put(c.type(), c);
    }

    /** Validates and returns the canonical form; throws 400 ANNOUNCEMENT_AUDIENCE_INVALID. */
    public Audience normalize(Audience raw) {
        if (raw == null) return Audience.empty();
        if (raw.v() != null && raw.v() != VERSION) throw invalid("受众版本不支持。");
        var all = new ArrayList<JsonNode>();
        if (raw.conditions().size() > MAX_CONDITIONS) throw invalid("受众条件最多 " + MAX_CONDITIONS + " 个。");
        var seen = new LinkedHashSet<String>();
        for (JsonNode node : raw.conditions()) {
            String type = node != null && node.isObject() && node.path("type").isString() ? node.path("type").asString() : null;
            var condition = type == null ? null : registry.get(type);
            if (condition == null) throw invalid("不认识的受众条件：" + (type == null ? "缺少 type" : type) + "。");
            if (!seen.add(type)) throw invalid("同一种受众条件只能写一个：" + type + "。");
            try { all.add(condition.normalize(node)); }
            catch (IllegalArgumentException e) { throw invalid(e.getMessage()); }
        }
        var testers = new ArrayList<String>();
        var names = new LinkedHashSet<String>();
        for (String name : raw.testerNames()) {
            String value = name == null ? "" : name.strip();
            if (value.isEmpty() || value.length() > 80 || value.chars().anyMatch(Character::isISOControl)) throw invalid("测试名单里有不合法的用户名。");
            if (names.add(value.toLowerCase(Locale.ROOT))) testers.add(value);
        }
        if (testers.size() > MAX_TESTERS) throw invalid("测试名单最多 " + MAX_TESTERS + " 个用户名。");
        return new Audience(VERSION, List.copyOf(all), List.copyOf(testers));
    }

    /** Every condition holds. Unknown types do not match. */
    public boolean matches(Audience audience, AudienceSubject subject) {
        for (JsonNode node : audience.conditions()) {
            var condition = registry.get(node.path("type").asString(""));
            if (condition == null || !condition.matches(node, subject)) return false;
        }
        return true;
    }

    public boolean isTester(Audience audience, String username) {
        if (username == null) return false;
        String key = username.toLowerCase(Locale.ROOT);
        return audience.testerNames().stream().anyMatch(n -> n.toLowerCase(Locale.ROOT).equals(key));
    }

    /** Types in the stored audience that this version does not know (the management platform marks them). */
    public List<String> unsupported(Audience audience) {
        return audience.conditions().stream().map(n -> n.path("type").asString("?")).filter(t -> !registry.containsKey(t)).toList();
    }

    public AudienceCondition.Estimate estimate(JsonNode node, long nowMs, boolean billingOn) {
        var condition = registry.get(node.path("type").asString(""));
        if (condition == null) return AudienceCondition.Estimate.IGNORED;
        return condition.estimate(node, nowMs, billingOn);
    }

    private static ProcessingException invalid(String message) {
        return new ProcessingException(HttpStatus.BAD_REQUEST, "ANNOUNCEMENT_AUDIENCE_INVALID", message);
    }

    private static void onlyFields(JsonNode node, String... allowed) {
        var ok = new java.util.HashSet<>(List.of(allowed));
        ok.add("type");
        for (String field : node.propertyNames()) if (!ok.contains(field)) throw new IllegalArgumentException("条件 " + node.path("type").asString() + " 不认识字段 " + field + "。");
    }

    /** Dotted numbers compared segment by segment; a malformed or missing reported version never reaches a minimum. */
    static boolean versionAtLeast(String actual, String minimum) {
        if (actual == null) return false;
        Matcher m = VERSION_PREFIX.matcher(actual);
        if (!m.find()) return false;
        String[] a = m.group(1).split("\\."), b = minimum.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            long x = i < a.length ? parse(a[i]) : 0, y = i < b.length ? parse(b[i]) : 0;
            if (x != y) return x > y;
        }
        return true;
    }
    private static long parse(String digits) { try { return Long.parseLong(digits); } catch (NumberFormatException e) { return Long.MAX_VALUE; } }

    // ---- the five condition types -----------------------------------------------------------------------------------------

    static final class SignedIn implements AudienceCondition {
        @Override public String type() { return "SIGNED_IN"; }
        @Override public ObjectNode normalize(JsonNode node) {
            onlyFields(node, "value");
            if (!node.path("value").isBoolean()) throw new IllegalArgumentException("SIGNED_IN 的 value 须为 true 或 false。");
            var out = NODES.objectNode(); out.put("type", type()); out.put("value", node.path("value").asBoolean());
            return out;
        }
        @Override public boolean matches(JsonNode node, AudienceSubject s) { return s.signedIn() == node.path("value").asBoolean(true); }
        @Override public Estimate estimate(JsonNode node, long nowMs, boolean billingOn) {
            // Accounts are signed in by definition: "visitors only" reaches no account.
            return node.path("value").asBoolean(true) ? Estimate.NONE : new Estimate("1=0", List.of(), false);
        }
    }

    static final class RegisteredDays implements AudienceCondition {
        private static final long DAY = 86_400_000L;
        @Override public String type() { return "REGISTERED_DAYS"; }
        @Override public ObjectNode normalize(JsonNode node) {
            onlyFields(node, "min", "max");
            Integer min = bound(node, "min"), max = bound(node, "max");
            if (min == null && max == null) throw new IllegalArgumentException("REGISTERED_DAYS 至少写 min 或 max。");
            if (min != null && max != null && min > max) throw new IllegalArgumentException("REGISTERED_DAYS 的 min 不能大于 max。");
            var out = NODES.objectNode(); out.put("type", type());
            if (min != null) out.put("min", min);
            if (max != null) out.put("max", max);
            return out;
        }
        private static Integer bound(JsonNode node, String field) {
            JsonNode v = node.path(field);
            if (v.isMissingNode() || v.isNull()) return null;
            if (!v.isIntegralNumber() || v.asInt() < 0 || v.asInt() > 36500) throw new IllegalArgumentException("REGISTERED_DAYS 的 " + field + " 须是 0 到 36500 的整数。");
            return v.asInt();
        }
        @Override public boolean matches(JsonNode node, AudienceSubject s) {
            if (s.registeredAtMs() == null) return false;
            long days = Math.max(0, (s.nowMs() - s.registeredAtMs()) / DAY);
            return (!node.hasNonNull("min") || days >= node.path("min").asInt()) && (!node.hasNonNull("max") || days <= node.path("max").asInt());
        }
        @Override public Estimate estimate(JsonNode node, long nowMs, boolean billingOn) {
            var parts = new ArrayList<String>(); var args = new ArrayList<Object>();
            // days = floor((now - created) / DAY): min <= days  <=>  created <= now - min*DAY; days <= max  <=>  created > now - (max+1)*DAY.
            if (node.hasNonNull("min")) { parts.add("u.created_at_ms<=?"); args.add(nowMs - node.path("min").asLong() * DAY); }
            if (node.hasNonNull("max")) { parts.add("u.created_at_ms>?"); args.add(nowMs - (node.path("max").asLong() + 1) * DAY); }
            return new Estimate(String.join(" AND ", parts), args, false);
        }
    }

    static final class Platform implements AudienceCondition {
        @Override public String type() { return "PLATFORM"; }
        @Override public ObjectNode normalize(JsonNode node) {
            onlyFields(node, "in");
            JsonNode in = node.path("in");
            if (!in.isArray() || in.isEmpty()) throw new IllegalArgumentException("PLATFORM 的 in 须是非空数组。");
            var values = new LinkedHashSet<String>();
            for (JsonNode v : in) {
                if (!v.isString() || !PLATFORMS.contains(v.asString())) throw new IllegalArgumentException("PLATFORM 只收 " + PLATFORMS + "。");
                values.add(v.asString());
            }
            var out = NODES.objectNode(); out.put("type", type());
            var array = out.putArray("in"); values.forEach(array::add);
            return out;
        }
        @Override public boolean matches(JsonNode node, AudienceSubject s) {
            for (JsonNode v : node.path("in")) if (v.asString("").equals(s.platform())) return true;
            return false;
        }
        @Override public Estimate estimate(JsonNode node, long nowMs, boolean billingOn) { return Estimate.IGNORED; }
    }

    static final class MinWebVersion implements AudienceCondition {
        @Override public String type() { return "MIN_WEB_VERSION"; }
        @Override public ObjectNode normalize(JsonNode node) {
            onlyFields(node, "value");
            String value = node.path("value").isString() ? node.path("value").asString().strip() : "";
            if (!VERSION_TEXT.matcher(value).matches()) throw new IllegalArgumentException("MIN_WEB_VERSION 的 value 须形如 1.0.40。");
            var out = NODES.objectNode(); out.put("type", type()); out.put("value", value);
            return out;
        }
        @Override public boolean matches(JsonNode node, AudienceSubject s) { return versionAtLeast(s.webVersion(), node.path("value").asString("")); }
        @Override public Estimate estimate(JsonNode node, long nowMs, boolean billingOn) { return Estimate.IGNORED; }
    }

    static final class Entitled implements AudienceCondition {
        @Override public String type() { return "ENTITLED"; }
        @Override public ObjectNode normalize(JsonNode node) {
            onlyFields(node, "value");
            if (!node.path("value").isBoolean()) throw new IllegalArgumentException("ENTITLED 的 value 须为 true 或 false。");
            var out = NODES.objectNode(); out.put("type", type()); out.put("value", node.path("value").asBoolean());
            return out;
        }
        /** While billing is off there are no entitlements to speak of and the condition is ignored (counts as met). */
        @Override public boolean matches(JsonNode node, AudienceSubject s) {
            Boolean entitled = s.entitled();
            return entitled == null || entitled == node.path("value").asBoolean(true);
        }
        @Override public Estimate estimate(JsonNode node, long nowMs, boolean billingOn) {
            if (!billingOn) return Estimate.NONE;
            String exists = "EXISTS(SELECT 1 FROM billing_entitlement e WHERE e.owner_username=u.username AND e.revoked_at_ms IS NULL AND e.starts_at_ms<=? AND e.ends_at_ms>?)";
            return new Estimate(node.path("value").asBoolean(true) ? exists : "NOT " + exists, List.of(nowMs, nowMs), false);
        }
    }
}
