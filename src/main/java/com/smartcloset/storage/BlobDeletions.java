package com.smartcloset.storage;

import com.smartcloset.ClosetProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Durable queue of stored files to delete (design 2026-12-22 §5.5), shared by the trash and by account closing. Callers
 * enqueue inside the transaction that deletes the rows, so the list survives a crash and a bucket outage; the files go in
 * the background with retries, and an entry leaves the queue only after the store confirms the files are gone.
 */
@Component
public class BlobDeletions {
    /** Everything under a prefix that ends with "/", or a single key. */
    public static final String PREFIX = "PREFIX", KEY = "KEY";
    /** Extra kinds for files that need more than a plain delete. {@code delete} must be repeatable. */
    public interface Handler { String kind(); void delete(String target) throws IOException; }
    public record Status(int pending, int failing, Long oldestCreatedAtMs) {}

    private static final Logger log = LoggerFactory.getLogger(BlobDeletions.class);
    private static final long MINUTE = 60_000L, DAY = 86_400_000L, MAX_BACKOFF = 6 * 60 * MINUTE;
    /** From this many failed attempts on an entry counts as failing: it is still retried, but somebody should look. */
    static final int FAILING = 5;
    private static final int BATCH = 200;
    private record Item(String id, String kind, String target, int passesLeft, int attempts) {}

    private final JdbcTemplate jdbc;
    private final BlobStore store;
    private final ImageVariants variants;
    private final ObjectProvider<Handler> handlers;
    private final Path local;
    private final boolean background;
    private ScheduledExecutorService timer;

    public BlobDeletions(JdbcTemplate jdbc, BlobStore store, ImageVariants variants, ObjectProvider<Handler> handlers, ClosetProperties properties,
                         @Value("${closet.storage-deletion.background:true}") boolean background) {
        this.jdbc = jdbc; this.store = store; this.variants = variants; this.handlers = handlers;
        this.local = properties.storageDir().toAbsolutePath().normalize(); this.background = background;
    }

    @PostConstruct void start() {
        if (!background) return;
        timer = Executors.newSingleThreadScheduledExecutor(r -> { var t = new Thread(r, "blob-deletion"); t.setDaemon(true); return t; });
        timer.scheduleWithFixedDelay(this::safeDrain, 60, 60, TimeUnit.SECONDS);
    }
    @PreDestroy void stop() { if (timer != null) timer.shutdownNow(); }
    private void safeDrain() {
        try { drain(System.currentTimeMillis()); }
        catch (RuntimeException e) { log.warn("Blob deletion round failed: {}", e.getClass().getSimpleName()); }
    }

    /** {@code passes} 2 looks again a day later, for files a late writer may have added after the first pass. */
    public void enqueue(String kind, String target, String reason, int passes) {
        if (kind.equals(PREFIX)) {
            if (!target.endsWith("/")) throw new IllegalArgumentException("A prefix must end with /");
            BlobStore.checked(target.substring(0, target.length() - 1));
        } else if (kind.equals(KEY)) BlobStore.checked(target);
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO blob_deletion(id,kind,target,reason,passes_left,attempts,not_before_ms,created_at_ms) VALUES(?,?,?,?,?,0,?,?)",
                UUID.randomUUID().toString(), kind, target, reason, passes, now, now);
    }

    /** Starts a round right after the current transaction commits instead of waiting for the next minute. */
    public void soon() {
        if (timer == null) return;
        if (!TransactionSynchronizationManager.isSynchronizationActive()) { timer.execute(this::safeDrain); return; }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { timer.execute(BlobDeletions.this::safeDrain); }
        });
    }

    /** Works through everything due; returns how many entries are finished. Synchronized: one round per process. */
    public synchronized int drain(long now) {
        int finished = 0;
        while (!Thread.currentThread().isInterrupted()) {
            var due = jdbc.query("SELECT id,kind,target,passes_left,attempts FROM blob_deletion WHERE not_before_ms<=? ORDER BY not_before_ms,created_at_ms,id LIMIT " + BATCH,
                    (r, n) -> new Item(r.getString(1), r.getString(2), r.getString(3), r.getInt(4), r.getInt(5)), now);
            if (due.isEmpty()) return finished;
            int failed = 0;
            for (var item : due) {
                try {
                    delete(item);
                    if (item.passesLeft() > 1) jdbc.update("UPDATE blob_deletion SET passes_left=passes_left-1,attempts=0,last_error=NULL,not_before_ms=? WHERE id=?", now + DAY, item.id());
                    else { jdbc.update("DELETE FROM blob_deletion WHERE id=?", item.id()); finished++; }
                } catch (IOException | RuntimeException e) {
                    int attempts = item.attempts() + 1;
                    String error = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
                    jdbc.update("UPDATE blob_deletion SET attempts=?,last_error=?,not_before_ms=? WHERE id=?", attempts,
                            error.substring(0, Math.min(200, error.length())), now + Math.min(MAX_BACKOFF, MINUTE << Math.min(attempts - 1, 9)), item.id());
                    if (attempts == FAILING) log.warn("Stored files still not deleted after {} attempts, retrying: {}", attempts, item.target());
                    // The store is probably down: leave the rest for the next round instead of waiting for every timeout.
                    if (++failed >= 5) return finished;
                }
            }
        }
        return finished;
    }

    public Status status() {
        return jdbc.queryForObject("SELECT COUNT(*),COALESCE(SUM(CASE WHEN attempts>=? THEN 1 ELSE 0 END),0),MIN(created_at_ms) FROM blob_deletion",
                (r, n) -> new Status(r.getInt(1), r.getInt(2), r.getObject(3, Long.class)), FAILING);
    }

    private void delete(Item item) throws IOException {
        switch (item.kind()) {
            case KEY -> { remove(item.target()); if (store.exists(item.target())) throw new IOException("still there"); }
            case PREFIX -> {
                for (var entry : store.list(item.target())) remove(entry.key());
                if (!store.list(item.target()).isEmpty()) throw new IOException("still there");
                removeLocalTree(item.target());
            }
            default -> {
                var handler = handlers.stream().filter(h -> h.kind().equals(item.kind())).findFirst().orElseThrow(() -> new IOException("no handler for " + item.kind()));
                handler.delete(item.target());
            }
        }
    }
    /** Scaled copies first: they are named after the original's version and cannot be found once it is gone. */
    private void remove(String key) throws IOException { variants.forget(key); store.delete(key); }

    /** Files that always stay on this disk (old job.json) and the empty directory. */
    private void removeLocalTree(String prefix) throws IOException {
        Path dir = local.resolve(prefix).normalize();
        if (!dir.startsWith(local) || dir.equals(local) || !Files.isDirectory(dir)) return;
        List<Path> paths;
        try (var walk = Files.walk(dir)) { paths = walk.sorted(Comparator.reverseOrder()).toList(); }
        for (var path : paths) Files.deleteIfExists(path);
    }
}
