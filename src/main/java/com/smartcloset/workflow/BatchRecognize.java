package com.smartcloset.workflow;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.security.ClosetIdentity;
import com.smartcloset.security.ClosetOwnership;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/**
 * Re-recognises many garments from one request. The browser used to send one request per garment and had to stay open
 * until the last one was accepted; here the server accepts the list at once and submits the recognition tasks itself, so
 * the page can be closed. The tasks are the same as the single "重新识别" ones (queued, run by the one worker). The job
 * list is kept in memory: a restart forgets the progress of a job, not the tasks already submitted.
 */
@Service
public class BatchRecognize {
    public static final int MAX = 300;
    private static final int KEEP_PER_OWNER = 10;
    private static final long KEEP_MS = 24L * 3600_000;
    public record Failure(String garmentId, String message) {}
    /** {@code completed}: submitted tasks that are no longer queued or running. */
    public record View(String id, int total, int submitted, int failed, int completed, int succeeded, boolean finished, long createdAtMs,
                       List<Failure> failures, List<String> jobIds) {}

    private static final class Run {
        final String id = UUID.randomUUID().toString(), owner; final long createdAtMs = System.currentTimeMillis(); final int total;
        final Set<UUID> request;
        final List<String> jobIds = new CopyOnWriteArrayList<>(); final List<Failure> failures = new CopyOnWriteArrayList<>();
        volatile int submitted; volatile boolean finished;
        Run(String owner, List<UUID> ids) { this.owner = owner; this.total = ids.size(); this.request = Set.copyOf(ids); }
    }

    private final WorkflowService workflows;
    private final ClosetOwnership ownership;
    private final JdbcTemplate db;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final Map<String, String> byKey = new ConcurrentHashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> { var t = new Thread(r, "batch-recognize"); t.setDaemon(true); return t; });

    public BatchRecognize(WorkflowService workflows, ClosetOwnership ownership, JdbcTemplate db) { this.workflows = workflows; this.ownership = ownership; this.db = db; }

    /** Starts (or, for the same key, returns) a batch of the signed-in user's garments; ids beyond {@link #MAX} are rejected. */
    public View start(UUID key, List<UUID> garmentIds) {
        String owner = ClosetIdentity.username();
        if (owner == null) throw ProcessingException.invalid("请先登录。");
        if (garmentIds == null || garmentIds.isEmpty()) throw ProcessingException.invalid("没有选择衣物。");
        var ids = new ArrayList<>(new LinkedHashSet<>(garmentIds));
        if (ids.size() > MAX) throw ProcessingException.invalid("一次最多重新识别 " + MAX + " 件。");
        String keyed = owner + ":" + key;
        var run = new Run(owner, ids);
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
            prune(owner);
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(SecurityContextHolder.getContext().getAuthentication());
            worker.execute(() -> submitAll(run, key, checked, context));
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

    private void submitAll(Run run, UUID key, List<UUID> ids, SecurityContext context) {
        SecurityContextHolder.setContext(context);
        try {
            for (UUID id : ids) {
                try {
                    var job = workflows.rerun(id, requestKey(run.owner, key, id), new Workflow.RerunRequest(List.of(Workflow.Step.recognize(null))));
                    run.jobIds.add(job.id().toString()); run.submitted++;
                } catch (ProcessingException e) {
                    run.failures.add(new Failure(id.toString(), e.getMessage()));
                } catch (Exception e) {
                    LoggerFactory.getLogger(getClass()).warn("batch recognize {} garment {}: {}", run.id, id, e.toString());
                    run.failures.add(new Failure(id.toString(), "提交失败"));
                }
            }
        } finally { run.finished = true; SecurityContextHolder.clearContext(); }
    }

    public Optional<View> get(String id) {
        var run = runs.get(id);
        return run == null || !Objects.equals(run.owner, ClosetIdentity.username()) ? Optional.empty() : Optional.of(view(run));
    }

    /** The signed-in user's recent batches, newest first. */
    public List<View> recent() {
        String owner = ClosetIdentity.username();
        return runs.values().stream().filter(r -> Objects.equals(r.owner, owner)).sorted(Comparator.comparingLong((Run r) -> r.createdAtMs).reversed()).limit(KEEP_PER_OWNER).map(this::view).toList();
    }

    private void prune(String owner) {
        long now = System.currentTimeMillis();
        runs.values().removeIf(r -> r.finished && now - r.createdAtMs > KEEP_MS);
        var mine = runs.values().stream().filter(r -> r.owner.equals(owner) && r.finished).sorted(Comparator.comparingLong((Run r) -> r.createdAtMs).reversed()).toList();
        for (int i = KEEP_PER_OWNER; i < mine.size(); i++) runs.remove(mine.get(i).id);
        byKey.values().removeIf(id -> !runs.containsKey(id));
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
