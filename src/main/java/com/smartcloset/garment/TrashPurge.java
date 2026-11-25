package com.smartcloset.garment;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.outfit.OutfitRepository;
import com.smartcloset.storage.ImageVariants;
import com.smartcloset.workflow.WorkflowFiles;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 回收站彻底删除（docs/design/2026-11-18-回收站：自动彻底删除设计.md）。衣物在回收站放满保留期（closet.trash.retention-days，
 * 默认 30 天）后由本类的清理线程删除，用户也可以在回收站里手动彻底删除单件、勾选的几件或全部。
 *
 * <p>删除的是这件衣物本身与只属于它的东西：衣物记录、识别与索引结果（向量、颜色、视觉、图片风格、查重、品类存疑、相似忽略）、
 * 它的处理任务（任务、步骤、调用记录、快速入柜记录、执行队列）以及这些任务产出的全部图片文件和缩略图；已保存搭配里移除这件，
 * 其余单品不动。不动的：推荐日志、穿着记录、推荐反馈与风格信号（只是历史里的 id，读取方按 id 汇总，缺了就跳过），已生成的
 * 上身图与作品（独立的图片），预设库（预设图片是复制出来的系统图片）。仍有任务在跑的衣物本轮跳过，下一轮再删。
 *
 * <p>先在一个事务里删数据库，提交后再删文件：文件删失败只会留下再也读不到的孤儿文件（记日志），不会出现记录还在、图片没了。
 */
@Component
public class TrashPurge {
    private static final Logger log = LoggerFactory.getLogger(TrashPurge.class);
    public static final int DEFAULT_DAYS = 30, MIN_DAYS = 1;
    private static final long DAY_MS = 86_400_000L;
    private static final int SWEEP_BATCH = 200;
    /** 用户一次手动删除的上限，与回收站列表一页一致；“清空回收站”分批调用。 */
    public static final int MANUAL_LIMIT = 200;

    public record Outcome(int purged, int busy) {}
    private enum Result { PURGED, BUSY, GONE }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final WorkflowFiles files;
    private final ImageVariants variants;
    private final OutfitRepository outfits;
    private final int retentionDays;
    private final boolean autoPurge;
    private final Duration interval;
    private ScheduledExecutorService timer;

    public TrashPurge(JdbcTemplate jdbc, PlatformTransactionManager manager, WorkflowFiles files, ImageVariants variants, OutfitRepository outfits,
                      @Value("${closet.trash.retention-days:30}") int retentionDays,
                      @Value("${closet.trash.auto-purge-enabled:true}") boolean autoPurge,
                      @Value("${closet.trash.sweep-interval:PT1H}") Duration interval) {
        if (retentionDays < MIN_DAYS) throw new IllegalArgumentException("closet.trash.retention-days 至少为 " + MIN_DAYS + " 天。");
        this.jdbc = jdbc; this.tx = new TransactionTemplate(manager); this.files = files; this.variants = variants; this.outfits = outfits;
        this.retentionDays = retentionDays; this.autoPurge = autoPurge; this.interval = interval;
    }

    public int retentionDays() { return retentionDays; }
    public boolean autoPurge() { return autoPurge; }
    /** 自动彻底删除的时刻；改动前移入、尚未补时间的按现在算（清理首轮会补上）。 */
    public long purgeAt(Long trashedAtMs) { return (trashedAtMs == null ? System.currentTimeMillis() : trashedAtMs) + retentionDays * DAY_MS; }

    @PostConstruct void start() {
        if (!autoPurge) return;
        timer = Executors.newSingleThreadScheduledExecutor(r -> { var t = new Thread(r, "trash-purge"); t.setDaemon(true); return t; });
        long every = Math.max(60, interval.toSeconds());
        timer.scheduleWithFixedDelay(this::safeSweep, 180, every, TimeUnit.SECONDS);
    }

    @PreDestroy void stop() { if (timer != null) timer.shutdownNow(); }

    private void safeSweep() {
        try { int purged = sweep(System.currentTimeMillis()); if (purged > 0) log.info("Trash purge removed {} garments past retention", purged); }
        catch (RuntimeException e) { log.warn("Trash purge round failed: {}", e.getClass().getSimpleName()); }
    }

    /** 一轮自动清理：先给没有移入时间的补上，再删已过保留期的（每轮至多 200 件，多的下一轮）。返回删掉的件数。 */
    public int sweep(long now) {
        jdbc.update("UPDATE garment SET trashed_at_ms=? WHERE closet_status='TRASHED' AND trashed_at_ms IS NULL", now);
        var due = jdbc.queryForList("SELECT id FROM garment WHERE closet_status='TRASHED' AND trashed_at_ms<=? ORDER BY trashed_at_ms,id LIMIT " + SWEEP_BATCH,
                String.class, now - retentionDays * DAY_MS);
        int purged = 0;
        for (String id : due) {
            try { if (purgeOne(id, null) == Result.PURGED) purged++; }
            catch (RuntimeException e) { log.warn("Trash purge skipped garment {}: {}", id, e.getClass().getSimpleName()); }
        }
        return purged;
    }

    /**
     * 用户手动彻底删除：ids 为 null 时删该账号回收站里的全部（至多 {@link #MANUAL_LIMIT} 件）。不在回收站或不属于该账号的 id
     * 一律报“没有找到”，不区分；仍有任务在跑的跳过并计入 busy。
     */
    public Outcome purge(String owner, List<UUID> ids) {
        List<String> targets;
        if (ids == null) {
            targets = jdbc.queryForList("SELECT id FROM garment WHERE owner_username=? AND closet_status='TRASHED' ORDER BY trashed_at_ms NULLS FIRST,id LIMIT " + MANUAL_LIMIT, String.class, owner);
        } else {
            if (ids.isEmpty()) return new Outcome(0, 0);
            if (ids.size() > MANUAL_LIMIT) throw ProcessingException.invalid("一次最多彻底删除 " + MANUAL_LIMIT + " 件。");
            targets = ids.stream().map(UUID::toString).distinct().toList();
            String marks = String.join(",", Collections.nCopies(targets.size(), "?"));
            var args = new ArrayList<Object>(targets); args.add(owner);
            int found = jdbc.queryForObject("SELECT COUNT(*) FROM garment WHERE id IN (" + marks + ") AND owner_username=? AND closet_status='TRASHED'", Integer.class, args.toArray());
            if (found != targets.size()) throw new ProcessingException(HttpStatus.NOT_FOUND, "TRASH_ITEM_NOT_FOUND", "有衣物已不在回收站，请刷新后再试。");
        }
        int purged = 0, busy = 0;
        for (String id : targets) {
            switch (purgeOne(id, owner)) { case PURGED -> purged++; case BUSY -> busy++; case GONE -> { } }
        }
        return new Outcome(purged, busy);
    }

    private Result purgeOne(String id, String owner) {
        List<String> doomedJobs = new ArrayList<>();
        Result result = tx.execute(status -> {
            var rows = jdbc.queryForList("SELECT owner_username,closet_status FROM garment WHERE id=? FOR UPDATE", id);
            if (rows.isEmpty()) return Result.GONE;
            String garmentOwner = (String) rows.getFirst().get("OWNER_USERNAME");
            if (owner != null && !owner.equals(garmentOwner)) return Result.GONE;
            if (!"TRASHED".equals(rows.getFirst().get("CLOSET_STATUS"))) return Result.GONE;
            if (jdbc.queryForObject("SELECT COUNT(*) FROM workflow_job WHERE garment_id=? AND status IN ('QUEUED','RUNNING','CANCEL_REQUESTED')", Integer.class, id) > 0) return Result.BUSY;
            var jobs = jdbc.queryForList("SELECT id FROM workflow_job WHERE garment_id=?", String.class, id);
            if (!jobs.isEmpty() && jdbc.queryForObject("SELECT COUNT(*) FROM execution_task WHERE business_id IN (" + marks(jobs) + ") AND status IN ('QUEUED','RUNNING','WAITING_QUOTA','CANCEL_REQUESTED')",
                    Integer.class, jobs.toArray()) > 0) return Result.BUSY;
            // 任务产出的图片若还被别处引用（预设库、其他衣物、别的快速入柜），这个任务连同图片保留，只解除与本衣物的关联。
            var kept = new HashSet<String>();
            if (!jobs.isEmpty()) {
                var args = new ArrayList<Object>(jobs); args.add(id); args.addAll(jobs);
                kept.addAll(jdbc.queryForList("SELECT DISTINCT a.job_id FROM image_asset a WHERE a.job_id IN (" + marks(jobs) + ") AND ("
                        + "a.id IN (SELECT asset_id FROM preset_image) OR a.id IN (SELECT display_asset_id FROM preset_garment) "
                        + "OR EXISTS (SELECT 1 FROM garment g WHERE g.id<>? AND (g.source_asset_id=a.id OR g.display_asset_id=a.id)) "
                        + "OR EXISTS (SELECT 1 FROM quick_intake q WHERE q.base_asset_id=a.id AND q.id NOT IN (" + marks(jobs) + ")))", String.class, args.toArray()));
            }
            jobs.stream().filter(job -> !kept.contains(job)).forEach(doomedJobs::add);

            outfits.forgetGarment(garmentOwner, UUID.fromString(id));
            for (String table : List.of("garment_embedding", "garment_image_style", "garment_color", "garment_visual", "garment_image_embedding",
                    "garment_duplicate_check", "garment_category_doubt", "garment_user_mark"))
                jdbc.update("DELETE FROM " + table + " WHERE garment_id=?", id);
            jdbc.update("DELETE FROM garment_similar_dismissal WHERE garment_a=? OR garment_b=?", id, id);
            jdbc.update("UPDATE workflow_job SET garment_id=NULL WHERE garment_id=?", id);
            jdbc.update("DELETE FROM garment WHERE id=?", id);
            if (!doomedJobs.isEmpty()) {
                String in = marks(doomedJobs); Object[] args = doomedJobs.toArray();
                jdbc.update("DELETE FROM execution_attempt WHERE task_id IN (SELECT id FROM execution_task WHERE kind IN ('WORKFLOW','QUICK') AND business_id IN (" + in + "))", args);
                jdbc.update("DELETE FROM execution_task WHERE kind IN ('WORKFLOW','QUICK') AND business_id IN (" + in + ")", args);
                jdbc.update("DELETE FROM quick_intake WHERE id IN (" + in + ")", args);
                jdbc.update("DELETE FROM workflow_step WHERE job_id IN (" + in + ")", args);
                jdbc.update("DELETE FROM generation_attempt WHERE job_id IN (" + in + ")", args);
                jdbc.update("DELETE FROM image_asset WHERE job_id IN (" + in + ")", args);
                jdbc.update("DELETE FROM workflow_job WHERE id IN (" + in + ")", args);
            }
            return Result.PURGED;
        });
        if (result == Result.PURGED) for (String job : doomedJobs) deleteFiles(job);
        return result;
    }

    /** 任务目录下的全部文件（原图、各步结果、识别与回执 JSON）及其缩略图。 */
    private void deleteFiles(String job) {
        try {
            for (var entry : files.store().list("workflows/" + job + "/")) {
                try { variants.forget(entry.key()); files.store().delete(entry.key()); }
                catch (IOException | RuntimeException e) { log.warn("Trash purge could not remove file {}: {}", entry.key(), e.getClass().getSimpleName()); }
            }
        } catch (IOException | RuntimeException e) { log.warn("Trash purge could not list files of job {}: {}", job, e.getClass().getSimpleName()); }
        // 本地目录（旧版的 job.json 等始终在本机）连同空目录一起删。
        var dir = files.directory(UUID.fromString(job));
        if (java.nio.file.Files.isDirectory(dir)) {
            try (var walk = java.nio.file.Files.walk(dir)) {
                for (var path : walk.sorted(Comparator.reverseOrder()).toList()) java.nio.file.Files.deleteIfExists(path);
            } catch (IOException | RuntimeException e) { log.warn("Trash purge could not remove directory of job {}: {}", job, e.getClass().getSimpleName()); }
        }
    }

    private static String marks(Collection<?> values) { return String.join(",", Collections.nCopies(values.size(), "?")); }
}
