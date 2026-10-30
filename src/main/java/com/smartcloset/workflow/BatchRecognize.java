package com.smartcloset.workflow;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.security.ClosetIdentity;
import com.smartcloset.security.ClosetOwnership;
import java.util.*;
import java.time.Duration;
import java.util.concurrent.*;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/**
 * Re-recognises many garments from one request. The browser used to send one request per garment and had to stay open
 * until the last one was accepted; here the server accepts the list at once and submits the recognition tasks itself, so
 * the page can be closed. The tasks are the same as the single "重新识别" ones (queued, run by the one worker).
 *
 * <p>Issue #174: every batch and its progress is also stored in {@code batch_recognize_run}. After a restart the list and
 * progress come back, a batch that was still submitting resumes where it stopped (the per-garment request keys are derived,
 * so a repeat never creates a second task), and the same Idempotency-Key returns the original batch. Finished batches are
 * removed after {@code closet.batch-recognize.retention} by a periodic cleanup.
 */
@Service
public class BatchRecognize {
    public static final int MAX = 300;
    private static final int LIST_LIMIT = 10;
    /** Finished batches kept per account (older ones go first), so one account cannot grow the table without bound. */
    private static final int KEEP_PER_OWNER = 50;
    public static final Duration DEFAULT_RETENTION = Duration.ofDays(7), DEFAULT_CLEANUP = Duration.ofHours(1);
    public record Failure(String garmentId, String message) {}
    /** {@code completed}: submitted tasks that are no longer queued or running. */
    public record View(String id, int total, int submitted, int failed, int completed, int succeeded, boolean finished, long createdAtMs,
                       List<Failure> failures, List<String> jobIds) {}

    private static final class Run {
        final String id, owner; final UUID key; final long createdAtMs; final int total;
        final Set<UUID> request;
        final List<UUID> checked = new CopyOnWriteArrayList<>();
        final List<String> jobIds = new CopyOnWriteArrayList<>(); final List<Failure> failures = new CopyOnWriteArrayList<>();
        volatile int submitted, processed; volatile boolean finished;
        Run(String owner, UUID key, List<UUID> ids) { this(UUID.randomUUID().toString(), owner, key, System.currentTimeMillis(), ids); }
        Run(String id, String owner, UUID key, long createdAtMs, List<UUID> ids) {
            this.id = id; this.owner = owner; this.key = key; this.createdAtMs = createdAtMs; this.total = ids.size(); this.request = Set.copyOf(ids);
        }
    }

    private final WorkflowService workflows;
    private final ClosetOwnership ownership;
    private final JdbcTemplate db;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final Map<String, String> byKey = new ConcurrentHashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> { var t = new Thread(r, "batch-recognize"); t.setDaemon(true); return t; });
    private final JsonMapper json = JsonMapper.builder().build();
    private final Duration retention, cleanupEvery;
    private ScheduledExecutorService janitor;

    public BatchRecognize(WorkflowService workflows, ClosetOwnership ownership, JdbcTemplate db) { this(workflows, ownership, db, DEFAULT_RETENTION, DEFAULT_CLEANUP); }
    @Autowired
    public BatchRecognize(WorkflowService workflows, ClosetOwnership ownership, JdbcTemplate db,
            @Value("${closet.batch-recognize.retention:P7D}") Duration retention,
            @Value("${closet.batch-recognize.cleanup-interval:PT1H}") Duration cleanupEvery) {
        this.workflows = workflows; this.ownership = ownership; this.db = db;
        this.retention = retention.isNegative() || retention.isZero() ? DEFAULT_RETENTION : retention;
        this.cleanupEvery = cleanupEvery.isNegative() || cleanupEvery.isZero() ? DEFAULT_CLEANUP : cleanupEvery;
    }

    /** Starts (or, for the same key, returns) a batch of the signed-in user's garments; ids beyond {@link #MAX} are rejected. */
    public View start(UUID key, List<UUID> garmentIds) {
        String owner = ClosetIdentity.username();
        if (owner == null) throw ProcessingException.invalid("请先登录。");
        if (garmentIds == null || garmentIds.isEmpty()) throw ProcessingException.invalid("没有选择衣物。");
        var ids = new ArrayList<>(new LinkedHashSet<>(garmentIds));
        if (ids.size() > MAX) throw ProcessingException.invalid("一次最多重新识别 " + MAX + " 件。");
        String keyed = owner + ":" + key;
        var run = new Run(owner, key, ids);
        runs.put(run.id, run);
        // Issue #170: claim the key atomically before any other work, so concurrent requests with one key share one batch.
        if (key != null) while (true) {
            String prior = byKey.putIfAbsent(keyed, run.id);
            if (prior == null) break;
            var existing = runs.get(prior);
            if (existing != null) {
                runs.remove(run.id);
                if (!existing.request.equals(run.request))
                    throw new ProcessingException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "这个幂等标识已用于另一批衣物，请刷新后重试。");
                return view(existing);
            }
            if (byKey.replace(keyed, prior, run.id)) break; // the earlier batch was pruned
        }
        try {
            var checked = new ArrayList<UUID>();
            for (UUID id : ids) {
                try { ownership.garment(id); checked.add(id); } catch (ProcessingException e) { run.failures.add(new Failure(id.toString(), "没有找到这件衣物")); }
            }
            run.checked.addAll(checked);
            insert(run, ids);
            cleanup();
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(SecurityContextHolder.getContext().getAuthentication());
            worker.execute(() -> submitAll(run, context));
        } catch (RuntimeException e) {
            runs.remove(run.id); if (key != null) byKey.remove(keyed, run.id);
            throw e;
        }
        return view(run);
    }

    /**
     * Second layer of deduplication: with a batch key, each garment's recognition request key is derived from the account,
     * the batch key and the garment, so a repeat of the same batch (even after a restart forgot it) returns the same task.
     */
    static UUID requestKey(String owner, UUID batchKey, UUID garmentId) {
        if (batchKey == null) return UUID.randomUUID();
        return UUID.nameUUIDFromBytes(("batch-recognize:" + owner + ":" + batchKey + ":" + garmentId).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Submits the garments of the run from its stored position on; the same code serves a new run and one resumed after a restart. */
    private void submitAll(Run run, SecurityContext context) {
        SecurityContextHolder.setContext(context);
        try {
            while (run.processed < run.checked.size()) {
                UUID id = run.checked.get(run.processed);
                try {
                    var job = workflows.rerun(id, requestKey(run.owner, run.key, id), new Workflow.RerunRequest(List.of(Workflow.Step.recognize(null))));
                    run.jobIds.add(job.id().toString()); run.submitted++;
                } catch (ProcessingException e) {
                    run.failures.add(new Failure(id.toString(), e.getMessage()));
                } catch (Exception e) {
                    LoggerFactory.getLogger(getClass()).warn("batch recognize {} garment {}: {}", run.id, id, e.toString());
                    run.failures.add(new Failure(id.toString(), "提交失败"));
                }
                run.processed++;
                save(run);
            }
        } finally { run.finished = true; SecurityContextHolder.clearContext(); save(run); }
    }

    // ---- storage (issue #174) ----

    private void insert(Run run, List<UUID> requested) {
        db.update("INSERT INTO batch_recognize_run(id,owner_username,idem_key,total,garment_ids_json,checked_json,processed,submitted,job_ids_json,failures_json,finished,created_at_ms,updated_at_ms) VALUES(?,?,?,?,?,?,0,0,?,?,FALSE,?,?)",
            run.id, run.owner, run.key == null ? null : run.key.toString(), run.total, json.writeValueAsString(requested.stream().map(UUID::toString).toList()),
            json.writeValueAsString(run.checked.stream().map(UUID::toString).toList()), "[]", json.writeValueAsString(run.failures), run.createdAtMs, System.currentTimeMillis());
    }

    /** Progress is best effort: a failed write must not stop the submission, the next step writes the whole state again. */
    private void save(Run run) {
        try {
            db.update("UPDATE batch_recognize_run SET processed=?,submitted=?,job_ids_json=?,failures_json=?,finished=?,updated_at_ms=? WHERE id=?",
                run.processed, run.submitted, json.writeValueAsString(run.jobIds), json.writeValueAsString(run.failures), run.finished, System.currentTimeMillis(), run.id);
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(getClass()).warn("batch recognize {}: progress not saved: {}", run.id, e.toString());
        }
    }

    private static List<String> strings(JsonNode array) { var out = new ArrayList<String>(); for (var n : array) out.add(n.asText()); return out; }

    /** Restores the stored batches (finished ones within the retention, every unfinished one) and resumes the unfinished. */
    @PostConstruct void recover() {
        long cutoff = System.currentTimeMillis() - retention.toMillis();
        var resumable = new ArrayList<Run>();
        try {
            var rows = db.query("SELECT id,owner_username,idem_key,garment_ids_json,checked_json,processed,submitted,job_ids_json,failures_json,finished,created_at_ms FROM batch_recognize_run WHERE finished=FALSE OR created_at_ms>=? ORDER BY created_at_ms",
                (r, n) -> {
                    var ids = strings(json.readTree(r.getString(4))).stream().map(UUID::fromString).toList();
                    var run = new Run(r.getString(1), r.getString(2), r.getString(3) == null ? null : UUID.fromString(r.getString(3)), r.getLong(11), ids);
                    strings(json.readTree(r.getString(5))).forEach(x -> run.checked.add(UUID.fromString(x)));
                    run.processed = r.getInt(6); run.submitted = r.getInt(7); run.finished = r.getBoolean(10);
                    run.jobIds.addAll(strings(json.readTree(r.getString(8))));
                    for (var f : json.readTree(r.getString(9))) run.failures.add(new Failure(f.path("garmentId").asText(), f.path("message").asText()));
                    return run;
                }, cutoff);
            for (var run : rows) {
                runs.put(run.id, run);
                if (run.key != null) byKey.putIfAbsent(run.owner + ":" + run.key, run.id);
                if (!run.finished) resumable.add(run);
            }
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(getClass()).warn("batch recognize: stored batches not restored: {}", e.toString());
        }
        for (var run : resumable) worker.execute(() -> resume(run));
        janitor = Executors.newSingleThreadScheduledExecutor(r -> { var t = new Thread(r, "batch-recognize-janitor"); t.setDaemon(true); return t; });
        janitor.scheduleWithFixedDelay(this::cleanup, cleanupEvery.toMillis(), cleanupEvery.toMillis(), TimeUnit.MILLISECONDS);
    }

    @PreDestroy public void close() { if (janitor != null) janitor.shutdownNow(); worker.shutdown(); }

    private void resume(Run run) {
        try {
            var roles = db.query("SELECT role FROM closet_user WHERE username=? AND enabled=1", (r, n) -> new SimpleGrantedAuthority("ROLE_" + r.getString(1)), run.owner);
            if (roles.isEmpty() || run.key == null) {
                // A disabled account must not get work done in its name; a run without a key could not be repeated safely.
                String why = roles.isEmpty() ? "账号已停用，剩余衣物未提交" : "服务重启时中断，剩余衣物未提交，请重新发起";
                for (int i = run.processed; i < run.checked.size(); i++) run.failures.add(new Failure(run.checked.get(i).toString(), why));
                run.processed = run.checked.size(); run.finished = true; save(run);
                return;
            }
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(run.owner, null, roles));
            submitAll(run, context);
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(getClass()).warn("batch recognize {}: resume failed: {}", run.id, e.toString());
            run.finished = true; save(run);
        }
    }

    /** Drops finished batches past the retention and each account's oldest beyond {@link #KEEP_PER_OWNER}, in memory and in the table. */
    public void cleanup() {
        try {
            long cutoff = System.currentTimeMillis() - retention.toMillis();
            var removed = new ArrayList<String>();
            runs.values().removeIf(r -> { boolean old = r.finished && r.createdAtMs < cutoff; if (old) removed.add(r.id); return old; });
            for (var owner : runs.values().stream().map(r -> r.owner).distinct().toList()) {
                var mine = runs.values().stream().filter(r -> r.owner.equals(owner) && r.finished).sorted(Comparator.comparingLong((Run r) -> r.createdAtMs).reversed()).toList();
                for (int i = KEEP_PER_OWNER; i < mine.size(); i++) { runs.remove(mine.get(i).id); removed.add(mine.get(i).id); }
            }
            byKey.values().removeIf(id -> !runs.containsKey(id));
            for (String id : removed) db.update("DELETE FROM batch_recognize_run WHERE id=?", id);
            db.update("DELETE FROM batch_recognize_run WHERE finished=TRUE AND created_at_ms<?", cutoff);
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(getClass()).warn("batch recognize: cleanup failed: {}", e.toString());
        }
    }

    public Optional<View> get(String id) {
        var run = runs.get(id);
        return run == null || !Objects.equals(run.owner, ClosetIdentity.username()) ? Optional.empty() : Optional.of(view(run));
    }

    /** The signed-in user's recent batches, newest first. */
    public List<View> recent() {
        String owner = ClosetIdentity.username();
        return runs.values().stream().filter(r -> Objects.equals(r.owner, owner)).sorted(Comparator.comparingLong((Run r) -> r.createdAtMs).reversed()).limit(LIST_LIMIT).map(this::view).toList();
    }

    private View view(Run run) {
        var ids = List.copyOf(run.jobIds);
        int completed = 0, succeeded = 0;
        for (int from = 0; from < ids.size(); from += 100) {
            var chunk = ids.subList(from, Math.min(ids.size(), from + 100));
            var marks = String.join(",", Collections.nCopies(chunk.size(), "?"));
            for (String status : db.queryForList("SELECT status FROM workflow_job WHERE id IN (" + marks + ")", String.class, chunk.toArray())) {
                if (!Set.of("QUEUED", "RUNNING", "CANCEL_REQUESTED").contains(status)) completed++;
                if ("SUCCEEDED".equals(status)) succeeded++;
            }
        }
        // Snapshot first: a subList view of the live list throws ConcurrentModificationException if the batch thread adds a failure meanwhile.
        var failures = List.copyOf(run.failures);
        return new View(run.id, run.total, run.submitted, failures.size(), completed, succeeded, run.finished, run.createdAtMs,
            failures.subList(0, Math.min(20, failures.size())), ids);
    }
}
