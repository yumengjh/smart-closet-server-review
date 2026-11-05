package com.smartcloset.storage;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Tencent Cloud CDN URL authentication. The CDN checks the signature and that timestamp + validity has not passed, then
 * serves from its cache or pulls from the private bucket with its own credentials.
 * <ul>
 * <li>TypeA: {@code /path?sign=timestamp-rand-uid-md5("/path-timestamp-rand-uid-key")}, decimal seconds (verified
 * against the example in Tencent's documentation).</li>
 * <li>TypeD: {@code /path?sign=md5("key/pathtimestamp")&t=timestamp}, decimal seconds (the console's default format).</li>
 * </ul>
 * The timestamp is the signing time, so links stamped at the start of a window stay identical, and cacheable, all window.
 */
final class CdnSigner {
    /** TypeA's rand and uid only add entropy; constants keep links stable within a window. */
    private static final String RAND = "0", UID = "0";

    private CdnSigner() {}

    /** {@code path} is the request path as sent, starting with "/" and already percent-encoded. */
    static URI sign(StorageSettings.Cdn cdn, String path, long stampSeconds) {
        String query = switch (cdn.authType()) {
            case "A" -> cdn.signParam() + "=" + typeA(path, stampSeconds, RAND, cdn.authKey());
            case "D" -> cdn.signParam() + "=" + md5(cdn.authKey() + path + stampSeconds) + "&" + cdn.timeParam() + "=" + stampSeconds;
            default -> throw new IllegalStateException("Unsupported CDN auth type " + cdn.authType());
        };
        return URI.create(cdn.base() + path + "?" + query);
    }

    static String typeA(String path, long stampSeconds, String rand, String key) {
        return stampSeconds + "-" + rand + "-" + UID + "-" + md5(path + "-" + stampSeconds + "-" + rand + "-" + UID + "-" + key);
    }

    static String md5(String text) {
        // CDN provider's A/B/C/D URL-authentication protocol requires MD5; not password hashing.
        // Protocol compatibility exception reviewed in docs/reports/security-issue-138-20261105.md.
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
