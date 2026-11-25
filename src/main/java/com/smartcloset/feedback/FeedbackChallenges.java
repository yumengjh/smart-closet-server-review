package com.smartcloset.feedback;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.security.AuditKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Proof of work for signed-out feedback (design §4.2). A challenge is stateless and signed:
 * {@code v1.<issuedAtMs>.<difficulty>.<16 random bytes base64url>.<signature>}. The browser looks for a decimal nonce such that
 * SHA-256(token + ":" + nonce) starts with {@code difficulty} zero bits. A token is accepted once, no sooner than the minimum wait
 * and no later than the time to live; only its digest is remembered.
 */
@Component
public class FeedbackChallenges {
    public record Challenge(String token, int difficulty, long minWaitMs) {}

    static final String INVALID_CODE = "FEEDBACK_CHALLENGE_INVALID";
    private static final Pattern NONCE = Pattern.compile("[0-9]{1,20}");
    private static final Pattern RANDOM = Pattern.compile("[A-Za-z0-9_-]{22}");
    private final AuditKey keys;
    private final JdbcTemplate db;
    private final FeedbackProperties properties;
    private final LongSupplier clock;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public FeedbackChallenges(AuditKey keys, JdbcTemplate db, FeedbackProperties properties) { this(keys, db, properties, System::currentTimeMillis); }
    FeedbackChallenges(AuditKey keys, JdbcTemplate db, FeedbackProperties properties, LongSupplier clock) {
        this.keys = keys; this.db = db; this.properties = properties; this.clock = clock;
    }

    public Challenge issue() { return issue(FEEDBACK); }

    /**
     * A challenge for one scope: {@code feedback} (signed-out feedback) or {@code email} (signed-out email code requests, design
     * 2026-11-24 §4.2). The scope is part of the signature, so a token solved for one cannot be spent on the other; the token format,
     * difficulty, minimum wait and time to live are the same.
     */
    public Challenge issue(String scope) {
        var bytes = new byte[16];
        random.nextBytes(bytes);
        String body = "v1." + clock.getAsLong() + "." + properties.challengeDifficulty() + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        return new Challenge(body + "." + sign(scope, body), properties.challengeDifficulty(), properties.challengeMinWait().toMillis());
    }

    /** Accepts a solved, fresh, unused token and remembers it; anything else answers 400 FEEDBACK_CHALLENGE_INVALID. */
    public void consume(String token, String nonce) { consume(FEEDBACK, token, nonce); }

    /** As {@link #consume(String, String)} for {@code scope}; the email scope answers 400 EMAIL_CHALLENGE_INVALID. */
    public void consume(String scope, String token, String nonce) {
        if (token == null || nonce == null || token.length() > 200 || !NONCE.matcher(nonce).matches()) throw invalid(scope);
        String[] parts = token.split("\\.", -1);
        if (parts.length != 5 || !"v1".equals(parts[0]) || !RANDOM.matcher(parts[3]).matches()) throw invalid(scope);
        String body = parts[0] + "." + parts[1] + "." + parts[2] + "." + parts[3];
        if (!MessageDigest.isEqual(sign(scope, body).getBytes(StandardCharsets.US_ASCII), parts[4].getBytes(StandardCharsets.US_ASCII))) throw invalid(scope);
        long issued; int difficulty;
        try { issued = Long.parseLong(parts[1]); difficulty = Integer.parseInt(parts[2]); }
        catch (NumberFormatException e) { throw invalid(scope); }
        long now = clock.getAsLong(), age = now - issued;
        if (age < properties.challengeMinWait().toMillis() || age > properties.challengeTtl().toMillis()) throw invalid(scope);
        // A token signed with a lower difficulty than today's setting still has to meet today's setting.
        if (leadingZeroBits(sha256(token + ":" + nonce)) < Math.max(difficulty, properties.challengeDifficulty())) throw invalid(scope);
        // Not inside a caller's transaction (the email code request books its limits afterwards); a replay is simply refused.
        try {
            db.update("INSERT INTO feedback_challenge_used(token_key,used_at_ms) VALUES(?,?)", keys.throttleKey("feedback-token:" + token), now);
        } catch (DuplicateKeyException replay) { throw invalid(scope); }
    }

    /** Forgets used tokens that could no longer be accepted anyway. */
    public int purge(long nowMs) { return db.update("DELETE FROM feedback_challenge_used WHERE used_at_ms<=?", nowMs - properties.challengeTtl().toMillis()); }

    public static final String FEEDBACK = "feedback", EMAIL = "email";
    static final String EMAIL_INVALID_CODE = "EMAIL_CHALLENGE_INVALID";

    /** The feedback scope keeps its original signing input, so tokens issued before this change stay valid. */
    private String sign(String scope, String body) {
        return keys.throttleKey((FEEDBACK.equals(scope) ? "feedback" : "challenge-" + scope) + "-challenge:" + body);
    }

    static byte[] sha256(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    static int leadingZeroBits(byte[] hash) {
        int bits = 0;
        for (byte b : hash) {
            if (b == 0) { bits += 8; continue; }
            return bits + Integer.numberOfLeadingZeros(b & 0xff) - 24;
        }
        return bits;
    }
    static ProcessingException invalid() { return invalid(FEEDBACK); }
    static ProcessingException invalid(String scope) {
        return new ProcessingException(HttpStatus.BAD_REQUEST, FEEDBACK.equals(scope) ? INVALID_CODE : EMAIL_INVALID_CODE, "安全校验没有通过，请再点一次发送。");
    }
}
