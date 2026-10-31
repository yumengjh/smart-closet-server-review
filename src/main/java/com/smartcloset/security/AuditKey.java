package com.smartcloset.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Server-side key that turns a typed login name into the one-way key stored in failed-login events (design
 * docs/design/2026-10-29-安全审计视图设计.md). {@code closet.audit.subject-key} wins; otherwise a random key is created on the
 * first start and kept in {@code <storage-dir>/audit-subject.key} (owner read/write only). The key is never logged or returned.
 * Rows written before the key existed used a plain SHA-256; {@link #matchingKeys(String)} still finds them.
 */
@Component
public class AuditKey {
    static final String FILE_NAME = "audit-subject.key";
    private final byte[] key;

    public AuditKey(@Value("${closet.audit.subject-key:}") String configured, @Value("${closet.storage-dir:./data}") String storageDir) {
        String value = configured == null ? "" : configured.strip();
        if (!value.isEmpty() && value.length() < 16) throw new IllegalArgumentException("closet.audit.subject-key 至少 16 个字符。");
        this.key = (value.isEmpty() ? loadOrCreate(Path.of(storageDir).resolve(FILE_NAME)) : value).getBytes(StandardCharsets.UTF_8);
    }

    private static String loadOrCreate(Path file) {
        try {
            if (Files.exists(file)) return readKey(file);
            Files.createDirectories(file.toAbsolutePath().getParent());
            var bytes = new byte[32]; new SecureRandom().nextBytes(bytes);
            String generated = HexFormat.of().formatHex(bytes);
            var temp = Files.createTempFile(file.toAbsolutePath().getParent(), "audit-key", ".tmp");
            try {
                try { Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException ignored) { /* non-POSIX file system */ }
                Files.writeString(temp, generated, StandardCharsets.UTF_8);
                try { Files.move(temp, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
                catch (FileAlreadyExistsException | java.nio.file.AtomicMoveNotSupportedException e) {
                    if (Files.exists(file)) return readKey(file);
                    Files.move(temp, file);
                }
            } finally { Files.deleteIfExists(temp); }
            return readKey(file);
        } catch (IOException e) { throw new IllegalStateException("无法读取或创建审计用户名密钥文件。", e); }
    }
    private static String readKey(Path file) throws IOException {
        String value = Files.readString(file, StandardCharsets.UTF_8).strip();
        if (value.length() < 16) throw new IllegalStateException("审计用户名密钥文件内容无效。");
        return value;
    }

    private static String normalize(String username) { return username == null ? "" : username.strip().toLowerCase(Locale.ROOT); }

    /** "~" plus 16 hex digits of HMAC-SHA256(key, normalized name). */
    public String nameKey(String username) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return "~" + HexFormat.of().formatHex(mac.doFinal(("login-audit:" + normalize(username)).getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    /** 32 hex digits of HMAC-SHA256(key, "login-throttle:" + value): the stored form of throttle subjects (names, addresses). */
    public String throttleKey(String value) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(("login-throttle:" + value).getBytes(StandardCharsets.UTF_8))).substring(0, 32);
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    /** Pre-key format (plain SHA-256), only used to find events written before the key existed. */
    static String legacyNameKey(String username) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(("login-audit:" + normalize(username)).getBytes(StandardCharsets.UTF_8));
            return "~" + HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** Every stored form a typed name can have: the name itself (real accounts), its current key and its legacy key. */
    public List<String> matchingKeys(String username) { return List.of(username, nameKey(username), legacyNameKey(username)); }
}
