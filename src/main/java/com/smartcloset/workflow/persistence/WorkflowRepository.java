package com.smartcloset.workflow.persistence;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.smartcloset.image.ProcessingException;
import com.smartcloset.workflow.Workflow.*;
import com.smartcloset.security.ClosetIdentity;
import java.time.Instant;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** Four business tables. No file or provider I/O is performed in these transactions. */
@Repository
public class WorkflowRepository {
    private final JobMapper jobs;
    private final StepMapper steps;
    private final AttemptMapper attempts;
    private final AssetMapper assets;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final com.smartcloset.garment.GarmentRepository garments;
    private final JdbcTemplate jdbc;
    private final com.smartcloset.security.QuotaPolicy quotas;
    @org.springframework.beans.factory.annotation.Value("${workflow.max-queued:30}") private int admissionMaxQueued = 30;
    @org.springframework.beans.factory.annotation.Value("${workflow.max-active-per-user:10}") private int admissionMaxUser = 10;

    public WorkflowRepository(JobMapper jobs, StepMapper steps, AttemptMapper attempts, AssetMapper assets,
            ObjectMapper json, PlatformTransactionManager manager, Flyway workflowMigrations,
            com.smartcloset.garment.GarmentRepository garments, JdbcTemplate jdbc,
            com.smartcloset.security.QuotaPolicy quotas) {
        this.quotas = quotas;
        this.jobs = jobs; this.steps = steps; this.attempts = attempts; this.assets = assets;
        this.json = json; this.tx = new TransactionTemplate(manager); this.garments = garments; this.jdbc = jdbc;
    }

    // Issue #198: single SELECTs need no monitor; writers that check-then-insert call them while holding it.
    public boolean exists(UUID id) { return jobs.selectById(id.toString()) != null; }

    public synchronized void insert(Job job, List<AssetRow> inputAssets) { insert(job, inputAssets, true); }
    public synchronized void insertImported(Job job, List<AssetRow> inputAssets) { insert(job, inputAssets, false); }
    private void insert(Job job, List<AssetRow> inputAssets, boolean bill) {
        tx.executeWithoutResult(t -> {
            JobRow row = row(job); row.version = 0L;
            jobs.insert(row);
            // Unified execution reserves each cloud stage immediately before dispatch.
            for (var result : job.steps()) steps.insert(step(job.id(), result));
            inputAssets.forEach(assets::insert);
            garments.submitted(job, inputAssets);
        });
    }

    public synchronized void retainAsset(UUID jobId,AssetRow asset){if(asset==null)return;if(!jobId.toString().equals(asset.jobId))throw ProcessingException.invalid("资产不属于此任务。");tx.executeWithoutResult(t->{requireRow(jobId);if(assetByFile(jobId,asset.fileName)==null)assets.insert(asset);});}
    public synchronized void save(Job job, AssetRow asset) {
        tx.executeWithoutResult(t -> {
            var before = requireRow(job.id());
            var next = row(job);
            next.selectedAssetId = before.selectedAssetId;
            next.parentJobId = before.parentJobId;
            next.version = before.version + 1;
            if (jobs.update(next, new UpdateWrapper<JobRow>().eq("id", before.id).eq("version", before.version)) != 1)
                throw new IllegalStateException("Concurrent workflow update");
            for (var result : job.steps()) steps.updateById(step(job.id(), result));
            if (asset != null && assetByFile(job.id(), asset.fileName) == null) assets.insert(asset);
            garments.progress(job, asset);
        });
    }

    public synchronized Job get(UUID id) {
        var row = requireRow(id);
        var results = steps.selectList(new QueryWrapper<StepRow>().eq("job_id", row.id).orderByAsc("step_no"))
                .stream().map(s -> json.readValue(s.resultJson, StepResult.class)).toList();
        return new Job(id, row.fingerprint, Status.valueOf(row.status), instant(row.createdAtMs), instant(row.updatedAtMs),
                json.readValue(row.requestJson, Request.class), row.inputUrl, row.outputUrl, row.requiresReview == 1,
                results, row.errorJson == null ? null : json.readValue(row.errorJson, Failure.class),
                uuid(row.parentJobId), uuid(row.selectedAssetId),
                assets.selectList(new QueryWrapper<AssetRow>().eq("job_id", row.id).orderByAsc("file_name")).stream().map(this::assetView).toList(),
                attempts.selectList(new QueryWrapper<AttemptRow>().eq("job_id", row.id).orderByAsc("step_no", "attempt_no"))
                        .stream().map(this::attemptView).toList());
    }

    public synchronized History history(int page, int size, Status status) {
        if (page < 1 || size < 1 || size > 50) throw ProcessingException.invalid("page 从 1 开始，size 为 1 到 50。");
        String owner = ClosetIdentity.username();
        var q = new QueryWrapper<JobRow>().eq(owner != null, "owner_username", owner).eq(status != null, "status", status == null ? null : status.name())
                .orderByDesc("created_at_ms", "id");
        var result = jobs.selectPage(new Page<JobRow>(page, size), q);
        // Issue #198: step counts of the whole page in one grouped query instead of two counts per job.
        var done = new HashMap<String, Integer>(); var all = new HashMap<String, Integer>();
        var ids = result.getRecords().stream().map(r -> r.id).toList();
        if (!ids.isEmpty()) jdbc.query("SELECT job_id,COUNT(*),SUM(CASE WHEN status='SUCCEEDED' THEN 1 ELSE 0 END) FROM workflow_step WHERE job_id IN ("
                + String.join(",", Collections.nCopies(ids.size(), "?")) + ") GROUP BY job_id",
                rs -> { all.put(rs.getString(1), rs.getInt(2)); done.put(rs.getString(1), rs.getInt(3)); }, ids.toArray());
        var items = result.getRecords().stream().map(r -> new Summary(UUID.fromString(r.id), Status.valueOf(r.status),
                instant(r.createdAtMs), instant(r.updatedAtMs), r.outputUrl,
                done.getOrDefault(r.id, 0), all.getOrDefault(r.id, 0), r.requiresReview == 1,
                uuid(r.selectedAssetId), uuid(r.parentJobId))).toList();
        return new History(items, result.getTotal(), page, size);
    }

    /** One row of the closet task list (issue #198): what {@code /api/closet/tasks} shows, without assets or attempts. */
    public record TaskRow(UUID id, Status status, Instant createdAt, Request request, String inputUrl, String outputUrl,
                          List<StepResult> steps, Failure error) {}
    /**
     * The caller's newest jobs with their steps in two queries, for the task list. Read only and without the monitor, so
     * the list never waits behind an upload or import that holds it; a job caught between two of its own writes shows the
     * committed part and is current on the next poll.
     */
    public List<TaskRow> recentTasks(int page, int size) {
        if (page < 1 || size < 1 || size > 50) throw ProcessingException.invalid("page 从 1 开始，size 为 1 到 50。");
        String owner = ClosetIdentity.username();
        var q = new QueryWrapper<JobRow>().eq(owner != null, "owner_username", owner).orderByDesc("created_at_ms", "id");
        var window = new Page<JobRow>(page, size); window.setSearchCount(false);
        var rows = jobs.selectPage(window, q).getRecords();
        if (rows.isEmpty()) return List.of();
        var byJob = new HashMap<String, List<StepResult>>();
        steps.selectList(new QueryWrapper<StepRow>().in("job_id", rows.stream().map(r -> r.id).toList()).orderByAsc("job_id", "step_no"))
                .forEach(s -> byJob.computeIfAbsent(s.jobId, k -> new ArrayList<>()).add(json.readValue(s.resultJson, StepResult.class)));
        return rows.stream().map(r -> new TaskRow(UUID.fromString(r.id), Status.valueOf(r.status), instant(r.createdAtMs),
                json.readValue(r.requestJson, Request.class), r.inputUrl, r.outputUrl, byJob.getOrDefault(r.id, List.of()),
                r.errorJson == null ? null : json.readValue(r.errorJson, Failure.class))).toList();
    }

    public synchronized long queuedCount() { return jobs.selectCount(new QueryWrapper<JobRow>().eq("status", "QUEUED")); }

    public synchronized long activeCount(String owner) {
        return jobs.selectCount(new QueryWrapper<JobRow>().eq("owner_username", owner).in("status", "QUEUED", "RUNNING", "CANCEL_REQUESTED"));
    }

    public synchronized void checkAdmission(String owner) {
        long batchQueued = jdbc.queryForObject("SELECT COUNT(DISTINCT batch_id) FROM batch_call WHERE status='QUEUED'", Long.class);
        if (admissionMaxQueued > 0 && queuedCount() + batchQueued >= admissionMaxQueued)
            throw new ProcessingException(HttpStatus.TOO_MANY_REQUESTS, "WORKFLOW_QUEUE_FULL", "等待队列已满，请稍后再提交。");
        if (owner != null && admissionMaxUser > 0) {
            long batches = jdbc.queryForObject("SELECT COUNT(DISTINCT c.batch_id) FROM batch_call c JOIN clothing_batch b ON b.id=c.batch_id WHERE b.owner_username=? AND c.status IN ('QUEUED','RUNNING')", Long.class, owner);
            if (activeCount(owner) + batches >= admissionMaxUser)
                throw new ProcessingException(HttpStatus.TOO_MANY_REQUESTS, "WORKFLOW_USER_LIMIT", "你的待处理任务已达上限，请等待完成后再提交。");
        }
    }

    public synchronized UUID claimNext() {
        var result = jobs.selectPage(new Page<JobRow>(1, 1, false),
                new QueryWrapper<JobRow>().eq("status", "QUEUED").orderByAsc("created_at_ms", "id"));
        if (result.getRecords().isEmpty()) return null;
        var row = result.getRecords().getFirst();
        int changed = jobs.update(null, new UpdateWrapper<JobRow>().eq("id", row.id).eq("status", "QUEUED")
                .eq("version", row.version).set("status", "RUNNING").set("updated_at_ms", System.currentTimeMillis())
                .set("version", row.version + 1));
        return changed == 1 ? UUID.fromString(row.id) : null;
    }

    public synchronized List<UUID> unfinished() {
        return jobs.selectList(new QueryWrapper<JobRow>().eq("processing_kind", "LEGACY").in("status", "RUNNING", "CANCEL_REQUESTED"))
                .stream().map(r -> UUID.fromString(r.id)).toList();
    }

    public synchronized String startAttempt(UUID jobId, int stepNo, com.smartcloset.generation.GenerationService.Prepared prepared) {
        return startAttempt(jobId, stepNo, prepared.provider(), prepared.model(), prepared);
    }
    public synchronized String startAttempt(UUID jobId, int stepNo, com.smartcloset.recognition.Recognition.Prepared prepared) {
        return startAttempt(jobId, stepNo, prepared.provider(), prepared.model(), prepared);
    }
    private String startAttempt(UUID jobId, int stepNo, String provider, String model, Object prepared) {
        var row = new AttemptRow(); row.id = UUID.randomUUID().toString(); row.jobId = jobId.toString();
        row.stepNo = stepNo; row.attemptNo = jdbc.queryForObject("SELECT COALESCE(MAX(attempt_no),0)+1 FROM generation_attempt WHERE job_id=? AND step_no=?",Integer.class,jobId.toString(),stepNo); row.providerId = provider; row.modelId = model;
        row.status = "DISPATCHING"; row.requestJson = json.writeValueAsString(prepared); row.startedAtMs = System.currentTimeMillis();
        attempts.insert(row);
        return row.id;
    }

    public synchronized void finishAttempt(String id, String status, String providerRequestId,
            tools.jackson.databind.JsonNode usage, String errorCode) {
        var row = attempts.selectById(id);
        row.status = status; row.providerRequestId = providerRequestId;
        row.usageJson = usage == null ? null : json.writeValueAsString(usage);
        row.errorCode = errorCode; row.finishedAtMs = System.currentTimeMillis(); attempts.updateById(row);
    }

    public synchronized void recoverAttempts(UUID id) {
        for (var row : attempts.selectList(new QueryWrapper<AttemptRow>().eq("job_id", id.toString()).eq("status", "DISPATCHING")))
            finishAttempt(row.id, "UNKNOWN", row.providerRequestId, null, "SERVER_RESTARTED");
    }

    public AssetRow asset(UUID id) {
        var row = assets.selectById(id.toString());
        if (row == null) throw new ProcessingException(HttpStatus.NOT_FOUND, "ASSET_NOT_FOUND", "没有找到该图片资产。");
        return row;
    }

    public AssetRow assetByFile(UUID id, String fileName) {
        return assets.selectOne(new QueryWrapper<AssetRow>().eq("job_id", id.toString()).eq("file_name", fileName));
    }

    public synchronized Job review(UUID jobId, UUID assetId, ReviewRequest request) {
        if (request == null || !Set.of("APPROVED", "REJECTED", "PENDING").contains(Objects.toString(request.decision(), ""))
                || (request.note() != null && request.note().length() > 1000))
            throw ProcessingException.invalid("decision 为 APPROVED、REJECTED 或 PENDING；备注最多 1000 字。");
        tx.executeWithoutResult(t -> {
            var job = requireRow(jobId); var asset = asset(assetId);
            if (!asset.jobId.equals(job.id) || "INPUT".equals(asset.kind) || "AI_PENDING".equals(asset.kind)) throw ProcessingException.invalid("请选择此任务的一张输出图片。");
            asset.reviewStatus = request.decision(); asset.reviewNote = request.note(); asset.reviewedAtMs = System.currentTimeMillis();
            assets.updateById(asset);
            if ("APPROVED".equals(request.decision())) job.selectedAssetId = asset.id;
            else if (asset.id.equals(job.selectedAssetId)) job.selectedAssetId = null;
            job.version++; job.updatedAtMs = System.currentTimeMillis(); jobs.updateById(job);
        });
        return get(jobId);
    }

    private JobRow requireRow(UUID id) {
        var row = jobs.selectById(id.toString());
        if (row == null) throw new ProcessingException(HttpStatus.NOT_FOUND, "WORKFLOW_NOT_FOUND", "没有找到该工作流。");
        return row;
    }
    private JobRow row(Job job) {
        var r = new JobRow(); r.id = job.id().toString(); r.fingerprint = job.fingerprint(); r.status = job.status().name();
        r.createdAtMs = job.createdAt().toEpochMilli(); r.updatedAtMs = job.updatedAt().toEpochMilli();
        r.requestJson = json.writeValueAsString(job.request()); r.inputUrl = job.inputUrl(); r.outputUrl = job.outputUrl();
        r.requiresReview = job.requiresReview() ? 1 : 0; r.errorJson = job.error() == null ? null : json.writeValueAsString(job.error());
        r.parentJobId = job.parentJobId() == null ? null : job.parentJobId().toString();
        r.selectedAssetId = job.selectedAssetId() == null ? null : job.selectedAssetId().toString();
        r.ownerUsername = ClosetIdentity.username();
        return r;
    }

    private void reserveQuota(Job job) {
        int units=(int)job.request().steps().stream().filter(s -> s.type()==Type.GENERATE || s.type()==Type.RECOGNIZE).count();
        reserveAiUnits(ClosetIdentity.username(),units);
    }
    public synchronized void reserveAiUnits(String owner, int units) {
        if(owner==null || units==0) return;
        tx.executeWithoutResult(t -> {
            jdbc.query("SELECT username FROM closet_user WHERE username=? FOR UPDATE",(r,n)->r.getString(1),owner);
            var today=java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
            var values=jdbc.query("SELECT used FROM ai_daily_quota WHERE owner_username=? AND quota_date=? FOR UPDATE",(r,n)->r.getInt(1),owner,java.sql.Date.valueOf(today));
            int used=values.isEmpty()?0:values.getFirst();
            if(used+units>quotas.imageDailyLimit(owner)) throw new ProcessingException(HttpStatus.TOO_MANY_REQUESTS,"AI_DAILY_QUOTA_EXCEEDED","今日剩余额度不足，本次需要 "+units+" 个云端任务额度。");
            if(values.isEmpty()) jdbc.update("INSERT INTO ai_daily_quota(owner_username,quota_date,used) VALUES(?,?,?)",owner,java.sql.Date.valueOf(today),units);
            else jdbc.update("UPDATE ai_daily_quota SET used=? WHERE owner_username=? AND quota_date=?",used+units,owner,java.sql.Date.valueOf(today));
        });
    }
    private StepRow step(UUID id, StepResult result) {
        var r = new StepRow(); r.id = id + ":" + result.index(); r.jobId = id.toString(); r.stepNo = result.index();
        r.stepType = result.type().name(); r.status = result.status().name(); r.resultJson = json.writeValueAsString(result); return r;
    }
    private Asset assetView(AssetRow r) {
        return new Asset(UUID.fromString(r.id), "/api/workflows/" + r.jobId + "/files/" + r.fileName, r.kind,
                r.sha256, r.byteSize, r.width, r.height, r.reviewStatus, r.reviewNote, instant(r.reviewedAtMs));
    }
    private Attempt attemptView(AttemptRow r) {
        return new Attempt(UUID.fromString(r.id), r.stepNo, r.providerId, r.modelId, r.providerRequestId, r.status,
                instant(r.startedAtMs), instant(r.finishedAtMs), r.usageJson == null ? null : json.readTree(r.usageJson), r.errorCode);
    }
    private static UUID uuid(String value) { return value == null ? null : UUID.fromString(value); }
    private static Instant instant(Long value) { return value == null ? null : Instant.ofEpochMilli(value); }
}
