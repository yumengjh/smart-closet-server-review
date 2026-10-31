package com.smartcloset.security;

import com.smartcloset.image.ProcessingException;
import java.util.UUID;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Per-user ceilings of issue #128, always counted from database rows (survive a restart, shared by every request thread):
 * garments outside the trash, stored picture bytes, picture uploads per minute and assistant replies running at once.
 * Refusals are 409 (a ceiling the user has to clear first) or 429 (wait and retry), each with a Chinese message.
 */
@Component
public class ResourceLimits {
    static final long UPLOAD_WINDOW_MS = 60_000;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ResourceLimitProperties limits;
    private final LongSupplier clock;

    @Autowired
    public ResourceLimits(JdbcTemplate db, PlatformTransactionManager manager, ResourceLimitProperties limits) {
        this(db, manager, limits, System::currentTimeMillis);
    }
    public ResourceLimits(JdbcTemplate db, PlatformTransactionManager manager, ResourceLimitProperties limits, LongSupplier clock) {
        this.db = db; this.tx = new TransactionTemplate(manager); this.limits = limits; this.clock = clock;
    }
    public ResourceLimitProperties properties() { return limits; }

    /** Garments that count against the ceiling: drafts and the closet, not the trash (trashing frees a place). */
    public int garmentCount(String owner) {
        return db.queryForObject("SELECT COUNT(*) FROM garment WHERE owner_username=? AND closet_status<>'TRASHED'", Integer.class, owner);
    }
    /** Picture bytes kept for the account: every image of its workflows (originals, cut-outs, results) plus batch originals. */
    public long storedBytes(String owner) {
        long images = db.queryForObject("SELECT COALESCE(SUM(a.byte_size),0) FROM image_asset a JOIN workflow_job j ON j.id=a.job_id WHERE j.owner_username=?", Long.class, owner);
        long batches = db.queryForObject("SELECT COALESCE(SUM(source_bytes),0) FROM clothing_batch WHERE owner_username=?", Long.class, owner);
        return images + batches;
    }

    /** Refuses when adding {@code adding} garments would pass the ceiling. */
    public void checkGarments(String owner, int adding) {
        int max = limits.maxGarmentsPerUser();
        if (owner == null || max <= 0) return;
        int count = garmentCount(owner);
        if (count + Math.max(adding, 1) > max)
            throw new ProcessingException(HttpStatus.CONFLICT, "GARMENT_LIMIT_REACHED",
                    "衣柜最多保存 " + max + " 件衣物（含未入柜，不含回收站），现在已有 " + count + " 件，"
                    + (adding > 1 ? "再添加 " + adding + " 件会超出。" : "不能再添加。") + "请先把不需要的衣物移入回收站。");
    }
    /** Refuses an upload of {@code adding} bytes once the account's stored pictures would pass the ceiling. */
    public void checkStorage(String owner, long adding) {
        long max = limits.maxStoragePerUser().toBytes();
        if (owner == null || max <= 0) return;
        long used = storedBytes(owner);
        if (used + Math.max(adding, 0) > max)
            throw new ProcessingException(HttpStatus.CONFLICT, "STORAGE_LIMIT_REACHED",
                    "图片存储已用 " + size(used) + "，上限 " + size(max) + "，这张照片放不下了。请联系管理员调整存储上限。");
    }
    /**
     * Books one picture upload in the 60-second window, or refuses with 429 and the seconds until a place frees up.
     * The account row lock serializes check and booking, so parallel uploads cannot all slip through.
     */
    public void recordUpload(String owner, long bytes) {
        int max = limits.uploadsPerMinute();
        if (owner == null || max <= 0) return;
        tx.executeWithoutResult(t -> {
            db.query("SELECT username FROM closet_user WHERE username=? FOR UPDATE", (r, n) -> r.getString(1), owner);
            long now = clock.getAsLong(), from = now - UPLOAD_WINDOW_MS;
            db.update("DELETE FROM upload_event WHERE owner_username=? AND created_at_ms<=?", owner, from);
            var times = db.queryForList("SELECT created_at_ms FROM upload_event WHERE owner_username=? ORDER BY created_at_ms DESC LIMIT ?",
                    Long.class, owner, max);
            if (times.size() >= max) {
                long wait = Math.max(1, (times.getLast() + UPLOAD_WINDOW_MS - now + 999) / 1000);
                throw new ProcessingException(HttpStatus.TOO_MANY_REQUESTS, "UPLOAD_RATE_LIMITED",
                        "上传太频繁：每分钟最多上传 " + max + " 张照片，请 " + wait + " 秒后再试。").retryAfter(Long.toString(wait));
            }
            db.update("INSERT INTO upload_event(id,owner_username,created_at_ms,byte_size) VALUES(?,?,?,?)",
                    UUID.randomUUID().toString(), owner, now, Math.max(bytes, 0));
        });
    }
    /**
     * Assistant replies already running for the account in other conversations (a stale run older than the timeout plus
     * 10 seconds no longer counts, same rule as AgentRepository). Call inside the transaction that holds the account lock.
     */
    public void checkAgentRuns(String owner, String session, long staleBeforeMs) {
        int max = limits.agentConcurrentRunsPerUser();
        if (owner == null || max <= 0) return;
        int running = db.queryForObject("SELECT COUNT(*) FROM agent_session WHERE owner_username=? AND id<>? AND active_run IS NOT NULL AND active_at>?",
                Integer.class, owner, session, staleBeforeMs);
        if (running >= max)
            throw new ProcessingException(HttpStatus.TOO_MANY_REQUESTS, "AGENT_CONCURRENCY_LIMIT",
                    "已有 " + running + " 个对话正在回复，同一账号最多同时进行 " + max + " 个，请等其中一个回复完成后再发送。");
    }

    static String size(long bytes) {
        if (bytes >= 1L << 30) return String.format(java.util.Locale.ROOT, "%.1f GB", bytes / (double) (1L << 30));
        if (bytes >= 1L << 20) return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (double) (1L << 20));
        return Math.max(1, (bytes + 1023) / 1024) + " KB";
    }
}
