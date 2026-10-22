package com.smartcloset.storage;

import java.net.URI;
import java.time.Duration;
import java.util.function.Function;

/**
 * closet.storage.* (env CLOSET_STORAGE_*). The command-line migration reads the same names from the environment,
 * so the server and the migration can never disagree about where objects go.
 */
public record StorageSettings(String type, URI endpoint, String region, String bucket, String accessKey, String secretKey,
                              String prefix, boolean pathStyle, String serve, Duration urlWindow, String variants, Cdn cdn) {
    public static final Duration PRIVATE_WINDOW = Duration.ofMinutes(5);

    /**
     * A CDN domain in front of the bucket (its origin is the bucket, with origin-pull authorisation for a private bucket).
     * Links are signed with Tencent Cloud CDN URL authentication: TypeA {@code ?sign=timestamp-rand-uid-md5} or TypeD
     * {@code ?sign=md5&t=timestamp}. validity must equal the "有效时间" set in the CDN console.
     */
    public record Cdn(URI base, String authType, String authKey, String signParam, String timeParam, Duration validity) {
        // Never print the key.
        @Override public String toString() { return "Cdn[base=" + base + ", authType=" + authType + ", validity=" + validity + "]"; }
    }

    public boolean s3() { return "s3".equals(type); }
    public boolean redirect() { return !"proxy".equals(serve); }
    /** List thumbnails are uploaded to the bucket and served from there (or the CDN), not from the server's disk. */
    public boolean variantsInBucket() { return s3() && "bucket".equals(variants); }

    /** Reads keys like "type", "s3.endpoint" through the given lookup; blanks fall back to the defaults. */
    public static StorageSettings of(Function<String, String> get) {
        String type = value(get, "type", "local").toLowerCase();
        if (!type.equals("local") && !type.equals("s3")) throw new IllegalArgumentException("CLOSET_STORAGE_TYPE 只能是 local 或 s3，当前是：" + type);
        String serve = value(get, "s3.serve", "redirect").toLowerCase();
        if (!serve.equals("redirect") && !serve.equals("proxy")) throw new IllegalArgumentException("CLOSET_STORAGE_S3_SERVE 只能是 redirect 或 proxy");
        String prefix = value(get, "s3.prefix", "").replaceAll("^/+", "");
        if (!prefix.isEmpty() && !prefix.endsWith("/")) prefix += "/";
        Duration window = duration(value(get, "s3.url-ttl", "1h"));
        if (window.compareTo(Duration.ofMinutes(1)) < 0 || window.compareTo(Duration.ofDays(3)) > 0)
            throw new IllegalArgumentException("CLOSET_STORAGE_S3_URL_TTL 需在 1 分钟到 3 天之间");
        String variants = value(get, "s3.variants", "local").toLowerCase();
        if (!variants.equals("local") && !variants.equals("bucket")) throw new IllegalArgumentException("CLOSET_STORAGE_S3_VARIANTS 只能是 local 或 bucket");
        if (variants.equals("bucket") && !type.equals("s3")) throw new IllegalArgumentException("CLOSET_STORAGE_S3_VARIANTS=bucket 需要 CLOSET_STORAGE_TYPE=s3");
        var settings = new StorageSettings(type, endpoint(value(get, "s3.endpoint", "")), value(get, "s3.region", ""),
                value(get, "s3.bucket", ""), value(get, "s3.access-key", ""), value(get, "s3.secret-key", ""), prefix,
                Boolean.parseBoolean(value(get, "s3.path-style", "false")), serve, window, variants, cdn(get, type, window));
        if (settings.s3()) settings.requireS3();
        return settings;
    }

    private static Cdn cdn(Function<String, String> get, String type, Duration window) {
        String raw = value(get, "cdn.base-url", "");
        if (raw.isEmpty()) return null;
        if (!type.equals("s3")) throw new IllegalArgumentException("CLOSET_STORAGE_CDN_BASE_URL 需要 CLOSET_STORAGE_TYPE=s3（CDN 回源到存储桶）");
        var base = URI.create(raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw);
        if (!"https".equals(base.getScheme()) && !"http".equals(base.getScheme()) || base.getHost() == null
                || (base.getPath() != null && !base.getPath().isEmpty()) || base.getQuery() != null)
            throw new IllegalArgumentException("CLOSET_STORAGE_CDN_BASE_URL 需形如 https://img.example.com（不带路径）");
        String authType = value(get, "cdn.auth-type", "A").toUpperCase().replace("TYPE", "");
        if (!authType.equals("A") && !authType.equals("D")) throw new IllegalArgumentException("CLOSET_STORAGE_CDN_AUTH_TYPE 只支持 A 或 D（腾讯云 CDN 鉴权 TypeA / TypeD）");
        // A private bucket must not be readable through the CDN without a signature.
        String key = value(get, "cdn.auth-key", "");
        if (!key.matches("[A-Za-z0-9]{6,40}")) throw new IllegalArgumentException("CLOSET_STORAGE_CDN_AUTH_KEY 需为 CDN 控制台鉴权配置里的主密钥（6–40 位字母或数字）");
        String sign = value(get, "cdn.sign-param", "sign"), time = value(get, "cdn.time-param", "t");
        if (!sign.matches("\\w{1,100}") || !time.matches("\\w{1,100}") || sign.equals(time)) throw new IllegalArgumentException("CLOSET_STORAGE_CDN_SIGN_PARAM / TIME_PARAM 只能是字母、数字或下划线，且不能相同");
        Duration validity = duration(value(get, "cdn.auth-ttl", window.multipliedBy(2).toSeconds() + "s"));
        // Links are stamped at the start of a url-ttl window and cached for up to that long, so they must outlive it.
        if (validity.compareTo(window.plusMinutes(5)) < 0 || validity.compareTo(Duration.ofDays(365)) > 0)
            throw new IllegalArgumentException("CLOSET_STORAGE_CDN_AUTH_TTL（须与 CDN 控制台“有效时间”一致）要比 CLOSET_STORAGE_S3_URL_TTL 至少长 5 分钟");
        return new Cdn(base, authType, key, sign, time, validity);
    }

    /** Spring property lookup: closet.storage.{key}. */
    public static StorageSettings of(org.springframework.core.env.Environment env) { return of(k -> env.getProperty("closet.storage." + k)); }
    /** Environment-variable lookup: CLOSET_STORAGE_{KEY}. */
    public static StorageSettings fromEnv(java.util.Map<String, String> env) {
        return of(k -> env.get("CLOSET_STORAGE_" + k.toUpperCase().replace('.', '_').replace('-', '_')));
    }

    public void requireS3() {
        var missing = new java.util.ArrayList<String>();
        if (endpoint == null) missing.add("CLOSET_STORAGE_S3_ENDPOINT");
        if (region.isBlank()) missing.add("CLOSET_STORAGE_S3_REGION");
        if (bucket.isBlank()) missing.add("CLOSET_STORAGE_S3_BUCKET");
        if (accessKey.isBlank()) missing.add("CLOSET_STORAGE_S3_ACCESS_KEY");
        if (secretKey.isBlank()) missing.add("CLOSET_STORAGE_S3_SECRET_KEY");
        if (!missing.isEmpty()) throw new IllegalArgumentException("使用存储桶需要配置：" + String.join("、", missing));
        if (!bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")) throw new IllegalArgumentException("存储桶名称无效：" + bucket);
    }

    @Override public String toString() {
        // Never print the secret.
        return "StorageSettings[type=" + type + ", endpoint=" + endpoint + ", region=" + region + ", bucket=" + bucket
                + ", prefix=" + prefix + ", pathStyle=" + pathStyle + ", serve=" + serve + ", urlWindow=" + urlWindow
                + ", variants=" + variants + ", cdn=" + cdn + "]";
    }

    private static String value(Function<String, String> get, String key, String fallback) {
        String v = get.apply(key);
        return v == null || v.isBlank() ? fallback : v.trim();
    }
    private static URI endpoint(String raw) {
        if (raw.isBlank()) return null;
        var uri = URI.create(raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw);
        if (!"https".equals(uri.getScheme()) && !"http".equals(uri.getScheme()) || uri.getHost() == null || (uri.getPath() != null && !uri.getPath().isEmpty()))
            throw new IllegalArgumentException("CLOSET_STORAGE_S3_ENDPOINT 需形如 https://cos.ap-guangzhou.myqcloud.com（不带桶名和路径）");
        return uri;
    }
    static Duration duration(String raw) {
        var m = java.util.regex.Pattern.compile("(\\d+)\\s*(s|m|h|d)").matcher(raw.trim().toLowerCase());
        if (!m.matches()) return Duration.parse(raw);
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2)) { case "s" -> Duration.ofSeconds(n); case "m" -> Duration.ofMinutes(n); case "h" -> Duration.ofHours(n); default -> Duration.ofDays(n); };
    }
}
