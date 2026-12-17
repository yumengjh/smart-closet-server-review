package com.smartcloset.garment;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.recognition.*;
import com.smartcloset.workflow.Workflow.*;
import com.smartcloset.workflow.persistence.AssetRow;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.*;

@Repository
public class GarmentRepository {
    public record View(UUID id, long revision, UUID sourceAssetId, String sourceUrl, String sourceOrigin,
                       UUID displayAssetId, String displayUrl, Recognition.Result automatic,
                       Map<String, List<String>> overrides, Map<String, List<String>> effective,
                       UUID latestRecognitionJobId, UUID appliedRecognitionJobId, List<Run> runs,
                       String status, String restoreStatus, long createdAtMs, long updatedAtMs, UUID latestImageJobId,
                       List<ImageOption> images, ImageProcessing imageProcessing, String name, boolean favorite) {}
    public record ImageProcessing(UUID jobId, String status, boolean stickerRequired, boolean stickerReady, UUID stickerAssetId) {}
    /** width/height are the stored picture's pixels, so previews can draw from a scaled copy and still lay out by the original. */
    public record ImageOption(UUID id, String url, String kind, String reviewStatus, boolean aiGenerated, Integer width, Integer height) {
        public ImageOption(UUID id,String url,String kind,String reviewStatus){this(id,url,kind,reviewStatus,false,null,null);}
        public ImageOption(UUID id,String url,String kind,String reviewStatus,boolean aiGenerated){this(id,url,kind,reviewStatus,aiGenerated,null,null);}
    }
    public record ClosetPage(List<View> items, long total, int page, int size) {}
    public record Run(UUID id, String status, long createdAtMs, String outputUrl) {}
    public record Edit(Long revision, Map<String, List<String>> fields, List<String> resetFields) {}
    public record SelectImage(Long revision, UUID assetId) {}
    /**
     * {@code wanted} (issue #197): true keeps the garment as 种草 (WANTED, seen online and not bought yet), false makes it
     * owned (ACTIVE); null keeps a garment that is already 种草 as it is and puts everything else in the closet.
     */
    public record Confirm(Long revision, UUID assetId, Map<String, List<String>> fields, List<String> resetFields, Boolean allowIncompleteSticker, Boolean wanted) {
        public Confirm(Long revision, UUID assetId, Map<String, List<String>> fields, List<String> resetFields, Boolean allowIncompleteSticker) {
            this(revision, assetId, fields, resetFields, allowIncompleteSticker, null);
        }
        public Confirm(Long revision, UUID assetId, Map<String, List<String>> fields, List<String> resetFields) {
            this(revision, assetId, fields, resetFields, false, null);
        }
    }
    /**
     * Issue #197: a garment saved as 种草 (seen online, not bought) is WANTED. Recommendations, counts, colour statistics,
     * exposure and management figures only ever read ACTIVE, so they leave it out without further changes; the closet,
     * search, duplicate checks and realtime try-on opt in with {@link #KEPT}.
     */
    public static final String WANTED = "WANTED";
    /** Garments that are in the closet, owned or 种草. */
    public static final Set<String> KEPT = Set.of("ACTIVE", WANTED);
    /** Values the closet list accepts for {@code status}; "ACTIVE,WANTED" lists both together. */
    public static final Set<String> LIST_STATUSES = Set.of("ACTIVE", WANTED, "DRAFT", "TRASHED", "ACTIVE,WANTED");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    public GarmentRepository(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager manager, Flyway workflowMigrations) {
        this.jdbc = jdbc; this.json = json; tx = new TransactionTemplate(manager);
    }
    private record Row(String id, long revision, String source, String display, String origin, String automatic, String overrides,
                       String latest, String applied, String latestImage, String status, String restoreStatus, long created, long updated) {}
    private Row row(UUID id, boolean lock) {
        var rows = jdbc.query("SELECT * FROM garment WHERE id=?" + (lock ? " FOR UPDATE" : ""), (r, n) -> new Row(r.getString("id"), r.getLong("revision"),
            r.getString("source_asset_id"), r.getString("display_asset_id"), r.getString("source_origin"), r.getString("automatic_json"), r.getString("overrides_json"),
            r.getString("latest_recognition_job_id"), r.getString("applied_recognition_job_id"), r.getString("latest_image_job_id"),
            r.getString("closet_status"), r.getString("restore_status"), r.getLong("created_at_ms"), r.getLong("updated_at_ms")), id.toString());
        if (rows.isEmpty()) throw new ProcessingException(HttpStatus.NOT_FOUND, "GARMENT_NOT_FOUND", "没有找到该衣物。");
        return rows.getFirst();
    }
    public View get(UUID id) {
        return tx.execute(t -> {
            var r = row(id, true); var overrides = overrides(r.overrides());
            var automatic = r.automatic() == null ? null : json.readValue(r.automatic(), Recognition.Result.class);
            var effective = effective(automatic, overrides);
            var runs = jdbc.query("SELECT id,status,created_at_ms,output_url FROM workflow_job WHERE garment_id=? ORDER BY created_at_ms DESC,id DESC",
                (rs, n) -> new Run(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3), rs.getString(4)), id.toString());
            var images = jdbc.query("SELECT a.id,j.id AS job_id,a.file_name,a.kind,a.review_status,a.width,a.height,(SELECT MIN(step_no) FROM workflow_step s WHERE s.job_id=j.id AND s.step_type='GENERATE' AND s.status='SUCCEEDED') AS generated_step FROM image_asset a JOIN workflow_job j ON a.job_id=j.id WHERE j.garment_id=? AND a.kind<>'AI_PENDING' ORDER BY j.created_at_ms,a.created_at_ms,a.file_name",
                    (rs,n) -> new ImageOption(UUID.fromString(rs.getString(1)), "/api/workflows/" + rs.getString(2) + "/files/" + rs.getString(3), rs.getString(4), rs.getString(5), "AI_ENHANCED".equals(rs.getString(4)) || "GENERATE".equals(rs.getString(4)) || rs.getObject("generated_step")!=null && rs.getString(3).matches("step-[0-5]\\.png") && Integer.parseInt(rs.getString(3).substring(5,6))>=rs.getInt("generated_step"),
                    (Integer) rs.getObject("width"), (Integer) rs.getObject("height")), id.toString());
            return new View(id, r.revision(), UUID.fromString(r.source()), assetUrl(r.source()), r.origin(), UUID.fromString(r.display()), assetUrl(r.display()),
                automatic, overrides, effective, uuid(r.latest()), uuid(r.applied()), runs,
                r.status(), r.restoreStatus(), r.created(), r.updated(), uuid(r.latestImage()), images, imageProcessing(r), jdbc.queryForObject("SELECT name FROM garment WHERE id=?", String.class, id.toString()), Boolean.TRUE.equals(jdbc.queryForObject("SELECT favorite FROM garment WHERE id=?", Boolean.class, id.toString())));
        });
    }
    private ImageProcessing imageProcessing(Row row) {
        if (row.latestImage() == null) return null;
        String status = jdbc.queryForObject("SELECT status FROM workflow_job WHERE id=?", String.class, row.latestImage());
        var steps = jdbc.query("SELECT result_json FROM workflow_step WHERE job_id=? AND step_type='STICKER' ORDER BY step_no DESC",
                (rs,n) -> json.readValue(rs.getString(1), StepResult.class), row.latestImage());
        if (steps.isEmpty()) return new ImageProcessing(uuid(row.latestImage()), status, false, false, null);
        var step = steps.getFirst();
        var assets = step.status() == Status.SUCCEEDED && step.outputUrl() != null
                ? jdbc.query("SELECT id FROM image_asset WHERE job_id=? AND kind IN ('STICKER','AI_ENHANCED','BASE') AND file_name=?",
                    (rs,n) -> UUID.fromString(rs.getString(1)), row.latestImage(), step.outputUrl().substring(step.outputUrl().lastIndexOf('/') + 1))
                : List.<UUID>of();
        if (assets.isEmpty()) {
            assets = jdbc.query("SELECT a.id FROM image_asset a JOIN workflow_job j ON a.job_id=j.id WHERE j.garment_id=? AND a.kind='BASE_STICKER' ORDER BY a.created_at_ms DESC",
                    (rs,n) -> UUID.fromString(rs.getString(1)), row.id());
        }
        return new ImageProcessing(uuid(row.latestImage()), status, true, !assets.isEmpty(), assets.isEmpty() ? null : assets.getFirst());
    }
    /**
     * Issue #198: the same views as {@link #get(UUID)} for a page of garments, in the given order, with a fixed number of
     * queries instead of about ten per garment. Read only: no transaction and no {@code FOR UPDATE}, so browsing never
     * waits on or blocks a writer. Ids that do not exist are left out; a garment whose rows are incomplete (missing
     * asset, missing image job) falls back to {@link #get(UUID)} so it fails exactly as before.
     */
    public List<View> views(List<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        var keys = ids.stream().map(UUID::toString).distinct().toList();
        record Full(Row row, String name, boolean favorite) {}
        var rows = new HashMap<String, Full>();
        jdbc.query("SELECT * FROM garment WHERE id IN (" + marks(keys) + ")", rs -> {
            rows.put(rs.getString("id"), new Full(new Row(rs.getString("id"), rs.getLong("revision"),
                rs.getString("source_asset_id"), rs.getString("display_asset_id"), rs.getString("source_origin"), rs.getString("automatic_json"), rs.getString("overrides_json"),
                rs.getString("latest_recognition_job_id"), rs.getString("applied_recognition_job_id"), rs.getString("latest_image_job_id"),
                rs.getString("closet_status"), rs.getString("restore_status"), rs.getLong("created_at_ms"), rs.getLong("updated_at_ms")),
                rs.getString("name"), rs.getBoolean("favorite")));
        }, keys.toArray());
        if (rows.isEmpty()) return List.of();
        var found = keys.stream().filter(rows::containsKey).toList();
        var assetIds = new ArrayList<String>();
        rows.values().forEach(f -> { assetIds.add(f.row().source()); assetIds.add(f.row().display()); });
        var assetUrls = new HashMap<String, String>();
        var distinctAssets = assetIds.stream().filter(Objects::nonNull).distinct().toList();
        if (!distinctAssets.isEmpty()) jdbc.query("SELECT id,job_id,file_name FROM image_asset WHERE id IN (" + marks(distinctAssets) + ")",
            rs -> { assetUrls.put(rs.getString(1), "/api/workflows/" + rs.getString(2) + "/files/" + rs.getString(3)); }, distinctAssets.toArray());
        var runs = new HashMap<String, List<Run>>();
        jdbc.query("SELECT garment_id,id,status,created_at_ms,output_url FROM workflow_job WHERE garment_id IN (" + marks(found) + ") ORDER BY created_at_ms DESC,id DESC",
            rs -> { runs.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(new Run(UUID.fromString(rs.getString(2)), rs.getString(3), rs.getLong(4), rs.getString(5))); }, found.toArray());
        var images = new HashMap<String, List<ImageOption>>();
        jdbc.query("SELECT j.garment_id,a.id,j.id AS job_id,a.file_name,a.kind,a.review_status,a.width,a.height,(SELECT MIN(step_no) FROM workflow_step s WHERE s.job_id=j.id AND s.step_type='GENERATE' AND s.status='SUCCEEDED') AS generated_step FROM image_asset a JOIN workflow_job j ON a.job_id=j.id WHERE j.garment_id IN (" + marks(found) + ") AND a.kind<>'AI_PENDING' ORDER BY j.created_at_ms,a.created_at_ms,a.file_name",
            rs -> { images.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(imageOption(rs)); }, found.toArray());
        // Image processing state of each garment's latest image job, the same steps as imageProcessing(Row) in bulk.
        var latestJobs = rows.values().stream().map(f -> f.row().latestImage()).filter(Objects::nonNull).distinct().toList();
        var jobStatus = new HashMap<String, String>();
        var stickerSteps = new HashMap<String, StepResult>();
        var jobAssets = new HashMap<String, List<String[]>>();
        if (!latestJobs.isEmpty()) {
            jdbc.query("SELECT id,status FROM workflow_job WHERE id IN (" + marks(latestJobs) + ")", rs -> { jobStatus.put(rs.getString(1), rs.getString(2)); }, latestJobs.toArray());
            jdbc.query("SELECT job_id,result_json FROM workflow_step WHERE job_id IN (" + marks(latestJobs) + ") AND step_type='STICKER' ORDER BY step_no DESC",
                rs -> { stickerSteps.putIfAbsent(rs.getString(1), json.readValue(rs.getString(2), StepResult.class)); }, latestJobs.toArray());
            jdbc.query("SELECT job_id,id,file_name FROM image_asset WHERE job_id IN (" + marks(latestJobs) + ") AND kind IN ('STICKER','AI_ENHANCED','BASE')",
                rs -> { jobAssets.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(new String[] {rs.getString(2), rs.getString(3)}); }, latestJobs.toArray());
        }
        var baseStickers = new HashMap<String, UUID>();
        var needBase = found.stream().filter(id -> {
            var r = rows.get(id).row(); var step = r.latestImage() == null ? null : stickerSteps.get(r.latestImage());
            return step != null && stickerAsset(step, jobAssets.get(r.latestImage())) == null;
        }).toList();
        if (!needBase.isEmpty()) jdbc.query("SELECT j.garment_id,a.id FROM image_asset a JOIN workflow_job j ON a.job_id=j.id WHERE j.garment_id IN (" + marks(needBase) + ") AND a.kind='BASE_STICKER' ORDER BY a.created_at_ms DESC",
            rs -> { baseStickers.putIfAbsent(rs.getString(1), UUID.fromString(rs.getString(2))); }, needBase.toArray());
        var out = new ArrayList<View>();
        for (var id : found) {
            var f = rows.get(id); var r = f.row();
            String source = assetUrls.get(r.source()), display = assetUrls.get(r.display());
            if (source == null || display == null || r.latestImage() != null && !jobStatus.containsKey(r.latestImage())) { out.add(get(UUID.fromString(id))); continue; }
            ImageProcessing processing = null;
            if (r.latestImage() != null) {
                var step = stickerSteps.get(r.latestImage());
                if (step == null) processing = new ImageProcessing(uuid(r.latestImage()), jobStatus.get(r.latestImage()), false, false, null);
                else {
                    UUID sticker = stickerAsset(step, jobAssets.get(r.latestImage()));
                    if (sticker == null) sticker = baseStickers.get(id);
                    processing = new ImageProcessing(uuid(r.latestImage()), jobStatus.get(r.latestImage()), true, sticker != null, sticker);
                }
            }
            var overrides = overrides(r.overrides());
            var automatic = r.automatic() == null ? null : json.readValue(r.automatic(), Recognition.Result.class);
            out.add(new View(UUID.fromString(id), r.revision(), UUID.fromString(r.source()), source, r.origin(), UUID.fromString(r.display()), display,
                automatic, overrides, effective(automatic, overrides), uuid(r.latest()), uuid(r.applied()), runs.getOrDefault(id, List.of()),
                r.status(), r.restoreStatus(), r.created(), r.updated(), uuid(r.latestImage()), images.getOrDefault(id, List.of()), processing, f.name(), f.favorite()));
        }
        return out;
    }
    /** The sticker step's own output asset, as imageProcessing(Row) finds it; null sends it to the BASE_STICKER fallback. */
    private static UUID stickerAsset(StepResult step, List<String[]> assets) {
        if (step.status() != Status.SUCCEEDED || step.outputUrl() == null || assets == null) return null;
        String file = step.outputUrl().substring(step.outputUrl().lastIndexOf('/') + 1);
        return assets.stream().filter(a -> a[1].equals(file)).findFirst().map(a -> UUID.fromString(a[0])).orElse(null);
    }
    private ImageOption imageOption(java.sql.ResultSet rs) throws java.sql.SQLException {
        String kind = rs.getString("kind"), file = rs.getString("file_name");
        return new ImageOption(UUID.fromString(rs.getString("id")), "/api/workflows/" + rs.getString("job_id") + "/files/" + file, kind, rs.getString("review_status"),
            "AI_ENHANCED".equals(kind) || "GENERATE".equals(kind) || rs.getObject("generated_step") != null && file.matches("step-[0-5]\\.png") && Integer.parseInt(file.substring(5, 6)) >= rs.getInt("generated_step"),
            (Integer) rs.getObject("width"), (Integer) rs.getObject("height"));
    }
    private static String marks(Collection<?> values) { return String.join(",", Collections.nCopies(values.size(), "?")); }
    /** Issue #198: effective fields of several garments in one query (task titles); unknown ids are left out. */
    public Map<UUID, Map<String, List<String>>> effectiveFields(Collection<UUID> ids) {
        var keys = ids.stream().filter(Objects::nonNull).map(UUID::toString).distinct().toList();
        var out = new HashMap<UUID, Map<String, List<String>>>();
        if (keys.isEmpty()) return out;
        jdbc.query("SELECT id,automatic_json,overrides_json FROM garment WHERE id IN (" + marks(keys) + ")", rs -> {
            out.put(UUID.fromString(rs.getString(1)), effectiveOf(rs.getString(2), rs.getString(3)));
        }, keys.toArray());
        return out;
    }
    /** Closet browsing orders; the projection already arrives newest-updated first, which is {@code updated}. */
    public static final Set<String> CLOSET_SORTS = Set.of("updated", "created", "created_asc", "favorite", "category", "color", "name");
    public ClosetPage listCloset(String owner, String status, String query, String category, String color, String season, int page, int size) {
        return listCloset(owner, status, query, category, color, season, page, size, "updated");
    }
    public ClosetPage listCloset(String owner, String status, String query, String category, String color, String season, int page, int size, String sort) {
        return listCloset(owner, status, query, category, color, season, page, size, sort, "");
    }
    public ClosetPage listCloset(String owner, String status, String query, String category, String color, String season, int page, int size, String sort, String tag) {
        if (page < 1 || size < 1 || size > 50) throw ProcessingException.invalid("page 从 1 开始，size 为 1 到 50。");
        if (!CLOSET_SORTS.contains(sort)) throw ProcessingException.invalid("sort 只能是 " + String.join("、", new TreeSet<>(CLOSET_SORTS)) + "。");
        var statuses = Set.of(status.split(","));
        String exactTag = tag == null || tag.isEmpty() ? "" : GarmentMarkService.normalizeTag(tag);
        var available = exactTag.isEmpty() ? projection(owner) : taggedProjection(owner, exactTag);
        var rows = sorted(owner, available.stream().filter(g -> statuses.contains(g.status()))
            .filter(g -> matches(g, query, category, color, season)).toList(), sort);
        int from = (int)Math.min(rows.size(), (long)(page - 1) * size), to = Math.min(rows.size(), from + size);
        return new ClosetPage(views(rows.subList(from, to).stream().map(Projection::id).toList()), rows.size(), page, size);
    }
    private List<Projection> sorted(String owner, List<Projection> rows, String sort) {
        if (sort.equals("updated")) return rows;
        if (sort.equals("favorite")) return rows.stream().sorted(Comparator.comparing((Projection g) -> !g.favorite())).toList();
        if (sort.startsWith("created")) {
            Map<UUID,Long> created = new HashMap<>();
            jdbc.query("SELECT id,created_at_ms FROM garment WHERE owner_username=?", rs -> { created.put(UUID.fromString(rs.getString(1)), rs.getLong(2)); }, owner);
            Comparator<Projection> order = Comparator.comparingLong(g -> created.getOrDefault(g.id(), 0L));
            return rows.stream().sorted(sort.equals("created") ? order.reversed() : order).toList();
        }
        // Text orders: pinyin collation, items without the value go last, ties keep the newest-updated order (stable sort).
        var collator = java.text.Collator.getInstance(java.util.Locale.CHINA);
        return rows.stream().sorted(Comparator.comparing((Projection g) -> sortKey(g, sort).isEmpty()).thenComparing(g -> sortKey(g, sort), collator)).toList();
    }
    private static String sortKey(Projection g, String sort) {
        if (sort.equals("name")) return g.name() == null ? "" : g.name().trim();
        var v = g.fields().getOrDefault(sort.equals("color") ? "primaryColor" : "category", List.of());
        return v.isEmpty() ? "" : v.getFirst();
    }
    public record Projection(UUID id, long revision, String status, String name, boolean favorite,
            Map<String,List<String>> fields, String family, boolean wearingConfirmed) {}
    /** Lightweight authoritative projection; no images, tasks or model calls. */
    public List<Projection> projection(String owner) {
        return jdbc.query("SELECT id,revision,closet_status,name,favorite,automatic_json,overrides_json FROM garment WHERE owner_username=? ORDER BY updated_at_ms DESC,id DESC",
                (rs, n) -> projectionRow(rs), owner);
    }
    private List<Projection> taggedProjection(String owner, String tag) {
        return jdbc.query("""
                SELECT g.id,g.revision,g.closet_status,g.name,g.favorite,g.automatic_json,g.overrides_json,m.tags_json
                FROM garment g JOIN garment_user_mark m ON m.garment_id=g.id AND m.owner_username=g.owner_username
                WHERE g.owner_username=? ORDER BY g.updated_at_ms DESC,g.id DESC
                """, rs -> {
            var rows = new ArrayList<Projection>();
            while (rs.next()) {
                if (GarmentMarkService.contains(json.readTree(rs.getString("tags_json")), tag)) rows.add(projectionRow(rs));
            }
            return rows;
        }, owner);
    }

    /** Exact tag filter for wardrobe search. Null means the request did not restrict the candidates. */
    public Set<String> searchTagCandidates(String owner, String tag) {
        String exactTag = tag == null ? "" : GarmentMarkService.normalizeTag(tag);
        if (exactTag.isEmpty()) return null;
        return jdbc.query("""
                SELECT g.id,m.tags_json FROM garment_user_mark m
                JOIN garment g ON g.id=m.garment_id AND g.owner_username=m.owner_username
                WHERE m.owner_username=? AND g.closet_status IN ('ACTIVE','WANTED')
                """, rs -> {
            var ids = new HashSet<String>();
            while (rs.next()) {
                if (GarmentMarkService.contains(json.readTree(rs.getString(2)), exactTag)) ids.add(rs.getString(1));
            }
            return ids;
        }, owner);
    }
    private Projection projectionRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        String automatic = rs.getString("automatic_json"), overrides = rs.getString("overrides_json");
        var userValues = overrides(overrides);
        var fields = effectiveOf(automatic, overrides);
        return new Projection(UUID.fromString(rs.getString("id")), rs.getLong("revision"), rs.getString("closet_status"),
                rs.getString("name"), rs.getBoolean("favorite"), fields,
                ClosetClassification.family(fields.getOrDefault("category", List.of())),
                List.of("fit", "thickness", "wearingModes").stream().allMatch(k -> userValues.containsKey(k) && !userValues.get(k).isEmpty()));
    }
    /** Projection plus where each effective field came from: USER for owner edits, otherwise the recognition state. */
    public record Sourced(Projection projection, Map<String,String> fieldStatus) {}
    private record SourcedRow(String id, long revision, String status, String name, boolean favorite, String automatic, String overrides) {}
    public List<Sourced> sourcedProjection(String owner) { return sourcedProjection(owner, false); }
    /** {@code includeWanted}: also 种草 garments (search only; recommendations always use the owned ones). */
    public List<Sourced> sourcedProjection(String owner, boolean includeWanted) {
        var rows = jdbc.query("SELECT id,revision,closet_status,name,favorite,automatic_json,overrides_json FROM garment WHERE owner_username=? AND closet_status"
                + (includeWanted ? " IN ('ACTIVE','WANTED')" : "='ACTIVE'") + " ORDER BY updated_at_ms DESC,id DESC", (rs, n) ->
                new SourcedRow(rs.getString("id"), rs.getLong("revision"), rs.getString("closet_status"), rs.getString("name"),
                    rs.getBoolean("favorite"), rs.getString("automatic_json"), rs.getString("overrides_json")), owner);
        // Release the shared connection before interpreting the wardrobe's JSON or classifying garments.
        var sourced = new ArrayList<Sourced>(rows.size());
        for (var row : rows) {
            var automatic = row.automatic() == null ? null : json.readValue(row.automatic(), Recognition.Result.class);
            var userValues = overrides(row.overrides()); var fields = effective(automatic, userValues);
            var status = new LinkedHashMap<String, String>();
            for (var key : fields.keySet()) status.put(key, userValues.containsKey(key) ? "USER" : automatic == null || automatic.attributes().get(key) == null ? "UNKNOWN" : automatic.attributes().get(key).status().name());
            var projection = new Projection(UUID.fromString(row.id()), row.revision(), row.status(), row.name(), row.favorite(), fields,
                ClosetClassification.family(fields.getOrDefault("category", List.of())),
                List.of("fit", "thickness", "wearingModes").stream().allMatch(k -> userValues.containsKey(k) && !userValues.get(k).isEmpty()));
            sourced.add(new Sourced(projection, status));
        }
        return sourced;
    }
    /** Issue #88: category of every garment in the closet or waiting to go in, and whether the owner set it themselves. */
    public record CategorySource(String id,String status,String name,List<String> category,boolean userConfirmed) {}
    public List<CategorySource> categorySources(String owner) {
        return jdbc.query("SELECT id,closet_status,name,automatic_json,overrides_json FROM garment WHERE owner_username=? AND closet_status IN ('ACTIVE','DRAFT')",(rs,n) -> {
            var userValues=overrides(rs.getString("overrides_json"));
            var fields=effectiveOf(rs.getString("automatic_json"),rs.getString("overrides_json"));
            // The subtype (garment-v8) is part of what the data says, so the picture check does not repeat it as a hint.
            String said=String.join(" ",Objects.toString(rs.getString("name"),""),String.join(" ",fields.getOrDefault("subtype",List.of()))).strip();
            return new CategorySource(rs.getString("id"),rs.getString("closet_status"),said.isEmpty()?null:said,fields.getOrDefault("category",List.of()),userValues.containsKey("category"));
        },owner);
    }
    /** Text sources for the local semantic index: effective fields plus recognition evidence. No images, no model calls. */
    public record CardSource(String id,long revision,String name,Map<String,List<String>> fields,String targetDescription,Map<String,String> evidence) {}
    public List<CardSource> cardSources(String owner,Collection<String> ids) {
        if(ids.isEmpty())return List.of();
        var placeholders=String.join(",",Collections.nCopies(ids.size(),"?"));var args=new ArrayList<Object>();args.add(owner);args.addAll(ids);
        return jdbc.query("SELECT id,revision,name,automatic_json,overrides_json FROM garment WHERE owner_username=? AND id IN ("+placeholders+")",(rs,n) -> {
            var automatic=rs.getString("automatic_json")==null?null:json.readValue(rs.getString("automatic_json"),Recognition.Result.class);
            var userValues=overrides(rs.getString("overrides_json"));var evidence=new LinkedHashMap<String,String>();
            if(automatic!=null)automatic.attributes().forEach((key,attribute) -> {if(!userValues.containsKey(key)&&attribute!=null&&attribute.evidence()!=null&&!attribute.evidence().isBlank())evidence.put(key,attribute.evidence());});
            return new CardSource(rs.getString("id"),rs.getLong("revision"),rs.getString("name"),effective(automatic,userValues),automatic==null||automatic.target()==null?null:automatic.target().description(),evidence);
        },args.toArray());
    }
    public static boolean matches(Projection item,String query,String category,String color,String season) {
        var f=item.fields();
        if(category!=null&&!category.isBlank()&&!ClosetClassification.matches(f.getOrDefault("category",List.of()),category))return false;
        if(color!=null&&!color.isBlank()&&!MetadataValues.matchesColor(f.getOrDefault("primaryColor",List.of()),color))return false;
        if(season!=null&&!season.isBlank()&&!f.getOrDefault("seasons",List.of()).contains(MetadataValues.canonical("seasons",season)))return false;
        String q=query==null?"":query.strip().toLowerCase(Locale.ROOT);
        return q.isBlank()||Objects.toString(item.name(),"").toLowerCase(Locale.ROOT).contains(q)||f.values().stream().flatMap(Collection::stream).anyMatch(v -> v.toLowerCase(Locale.ROOT).contains(q))||ClosetClassification.matches(f.getOrDefault("category",List.of()),q);
    }
    public record BasicEdit(Long revision,String name,Boolean favorite) {}
    public View editBasic(String owner,UUID id,BasicEdit request) {
        if(request==null||request.revision()==null)throw ProcessingException.invalid("需要当前 revision。");
        if(request.name()!=null&&(request.name().isBlank()||request.name().length()>100))throw ProcessingException.invalid("名称为 1 到 100 字。");
        tx.executeWithoutResult(t -> {
            var current=row(id,true);checkRevision(current,request.revision());
            if(jdbc.queryForObject("SELECT COUNT(*) FROM garment WHERE id=? AND owner_username=?",Integer.class,id.toString(),owner)!=1)throw new ProcessingException(HttpStatus.NOT_FOUND,"GARMENT_NOT_FOUND","没有找到该衣物。");
            if(request.name()!=null)jdbc.update("UPDATE garment SET name=? WHERE id=?",request.name().strip(),id.toString());
            if(request.favorite()!=null)jdbc.update("UPDATE garment SET favorite=? WHERE id=?",request.favorite(),id.toString());
            jdbc.update("UPDATE garment SET revision=revision+1,updated_at_ms=? WHERE id=?",System.currentTimeMillis(),id.toString());
        });return get(id);
    }
    /** Only confirmed, currently visible clothes (owned or 种草) contribute reusable account-specific choices. */
    public Map<String, List<String>> metadataOptions(String owner) {
        var all = new ArrayList<Map<String, List<String>>>();
        jdbc.query("SELECT automatic_json,overrides_json FROM garment WHERE owner_username=? AND closet_status IN ('ACTIVE','WANTED')", (rs, n) -> {
            all.add(effectiveOf(rs.getString(1), rs.getString(2)));
            return null;
        }, owner);
        return metadataChoices(all);
    }
    /** The choices of {@link #metadataOptions(String)} over given effective values; the guest snapshot reuses it for the clothes it publishes. */
    public static Map<String, List<String>> metadataChoices(Collection<Map<String, List<String>>> effectives) {
        var choices = new LinkedHashMap<String, SortedSet<String>>();
        for (var field : RecognitionSchema.FIELDS) choices.put(field.key(), new TreeSet<>());
        for (var effective : effectives) effective.forEach((key, values) -> {
            choices.get(key).addAll(values);
            if (key.equals("primaryColor")) for (String value : values) choices.get(key).add(MetadataValues.colorFamily(value));
        });
        var result = new LinkedHashMap<String, List<String>>();
        choices.forEach((key, values) -> result.put(key, List.copyOf(values)));
        return result;
    }
    public List<RecognitionSchema.Field> metadataFields(String owner) { return metadataFields(metadataOptions(owner)); }
    public static List<RecognitionSchema.Field> metadataFields(Map<String, List<String>> choices) {
        return RecognitionSchema.FIELDS.stream().map(f -> {
            var values = new LinkedHashSet<>(f.options()); values.addAll(choices.get(f.key()));
            return new RecognitionSchema.Field(f.key(), f.label(), List.copyOf(values), f.multiple(), f.suggestion());
        }).toList();
    }
    /** Category family of one stored row (closet-families-v1), for aggregate exports that must not load whole wardrobes. */
    public String family(String automaticJson, String overridesJson) {
        return ClosetClassification.family(effectiveOf(automaticJson, overridesJson == null ? "{}" : overridesJson).getOrDefault("category", List.of()));
    }
    /**
     * Issue #198: effective fields by the stored JSON itself. Whole-wardrobe reads (closet list, metadata options,
     * picture checks, exports) parsed every recognition result on every request; the key is a digest of both texts, so
     * any change to either, with or without a new revision, is a new entry and nothing stale is ever served.
     */
    private static final int EFFECTIVE_MEMO = 5000;
    private final Map<String, Map<String, List<String>>> effectiveMemo = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Map<String, List<String>>> eldest) { return size() > EFFECTIVE_MEMO; }
    });
    private Map<String, List<String>> effectiveOf(String automaticJson, String overridesJson) {
        String key = com.smartcloset.workflow.WorkflowFiles.hash(((automaticJson == null ? "\0null" : automaticJson) + "\0" + overridesJson).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var hit = effectiveMemo.get(key);
        if (hit == null) {
            var automatic = automaticJson == null ? null : json.readValue(automaticJson, Recognition.Result.class);
            var fields = new LinkedHashMap<String, List<String>>();
            effective(automatic, overrides(overridesJson)).forEach((k, v) -> fields.put(k, List.copyOf(v)));
            hit = Collections.unmodifiableMap(fields);
            effectiveMemo.put(key, hit);
        }
        // A fresh map per caller (the lists are immutable), so no caller can change what another one reads.
        return new LinkedHashMap<>(hit);
    }
    private Map<String, List<String>> effective(Recognition.Result automatic, Map<String, List<String>> overrides) {
        var values = new LinkedHashMap<String, List<String>>();
        for (var field : RecognitionSchema.FIELDS) values.put(field.key(), MetadataValues.canonical(field.key(), overrides.containsKey(field.key())
            ? overrides.get(field.key()) : automatic == null || !automatic.attributes().containsKey(field.key()) ? List.of() : automatic.attributes().get(field.key()).values()));
        if (overrides.containsKey("canWearAlone")) values.put("canWearAlone", overrides.get("canWearAlone"));
        return values;
    }
    /**
     * Display image paths of the garments among the ids, in one query; for cards that only need a picture. With an
     * owner only that owner's garments answer; null is for ids already taken from the owner's own inventory.
     */
    public Map<String, String> displayUrls(String owner, Collection<String> ids) {
        if (ids.isEmpty()) return Map.of();
        var urls = new HashMap<String, String>();
        var args = new ArrayList<Object>(ids); if (owner != null) args.add(owner);
        jdbc.query("SELECT g.id,a.job_id,a.file_name FROM garment g JOIN image_asset a ON a.id=g.display_asset_id WHERE g.id IN ("
                + String.join(",", Collections.nCopies(ids.size(), "?")) + ")" + (owner != null ? " AND g.owner_username=?" : ""),
                rs -> { urls.put(rs.getString(1), "/api/workflows/" + rs.getString(2) + "/files/" + rs.getString(3)); }, args.toArray());
        return urls;
    }
    public String assetUrl(String id) {
        return jdbc.queryForObject("SELECT job_id,file_name FROM image_asset WHERE id=?", (r,n) -> "/api/workflows/" + r.getString(1) + "/files/" + r.getString(2), id);
    }
    /** Called inside the workflow insert transaction, after its input asset has been saved. */
    public void submitted(Job job, List<AssetRow> assets) {
        UUID id = job.request().garmentId(); if (id == null) return;
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM garment WHERE id=?", Integer.class, id.toString());
        if (count == 0) {
            var source = assets.stream().filter(a -> "INPUT".equals(a.kind)).findFirst().orElseThrow();
            jdbc.update("INSERT INTO garment(id,source_asset_id,display_asset_id,source_origin,overrides_json,display_user_selected,revision,created_at_ms,updated_at_ms,owner_username,closet_status) VALUES(?,?,?,?,?,0,0,?,?,?,'DRAFT')",
                id.toString(), source.id, source.id, job.request().sourceOrigin().name(), "{}", job.createdAt().toEpochMilli(), job.createdAt().toEpochMilli(), com.smartcloset.security.ClosetIdentity.username());
        }
        row(id, true);
        // A replacement upload belongs to the caller; future reruns must use that photo, never the shared source.
        if (count > 0 && job.request().sourceOrigin() == Origin.USER_UPLOAD && job.parentJobId() == null
                && jdbc.queryForObject("SELECT COUNT(*) FROM garment WHERE id=? AND preset_id IS NOT NULL", Integer.class, id.toString()) > 0) {
            assets.stream().filter(a -> "INPUT".equals(a.kind)).findFirst().ifPresent(a ->
                jdbc.update("UPDATE garment SET source_asset_id=? WHERE id=?", a.id, id.toString()));
        }
        if (job.request().steps().stream().anyMatch(s -> s.type() == Type.RECOGNIZE))
            jdbc.update("UPDATE garment SET latest_recognition_job_id=?,revision=revision+1,updated_at_ms=? WHERE id=?", job.id().toString(), System.currentTimeMillis(), id.toString());
        if (job.request().steps().stream().anyMatch(s -> s.type() != Type.RECOGNIZE))
            jdbc.update("UPDATE garment SET latest_image_job_id=?,revision=revision+1,updated_at_ms=? WHERE id=?", job.id().toString(), System.currentTimeMillis(), id.toString());
        jdbc.update("UPDATE workflow_job SET garment_id=?,owner_username=? WHERE id=?", id.toString(), com.smartcloset.security.ClosetIdentity.username(), job.id().toString());
    }
    /** A stale run cannot replace a newer request. User fields always live in a separate map. */
    public void progress(Job job, AssetRow asset) {
        UUID id = job.request().garmentId(); if (id == null) return;
        var r = row(id, true);
        for (var s : job.steps()) if (s.recognition() != null && job.id().toString().equals(r.latest()) && !job.id().toString().equals(r.applied()) && !s.recognition().blocksImages()) {
            jdbc.update("UPDATE garment SET automatic_json=?,applied_recognition_job_id=?,revision=revision+1,updated_at_ms=? WHERE id=?",
                json.writeValueAsString(s.recognition()), job.id().toString(), System.currentTimeMillis(), id.toString());
        }
        if (asset != null && !"INPUT".equals(asset.kind))
            jdbc.update("UPDATE garment SET display_asset_id=?,source_origin=CASE WHEN source_origin='PRESET' THEN 'USER_UPLOAD' ELSE source_origin END,revision=revision+1,updated_at_ms=? WHERE id=? AND latest_image_job_id=? AND display_user_selected=0 AND closet_status!='TRASHED'",
                asset.id, System.currentTimeMillis(), id.toString(), job.id().toString());
    }
    /** The garment belongs to the signed-in user and was imported from the preset library. */
    public boolean presetCopyOfCaller(UUID id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM garment WHERE id=? AND owner_username=? AND preset_id IS NOT NULL AND closet_status!='TRASHED'", Integer.class,
            id.toString(), com.smartcloset.security.ClosetIdentity.username()) == 1;
    }
    static List<String> normalizeUserField(String key, List<String> values) {
        if (!key.equals("canWearAlone")) return RecognitionSchema.normalizeValues(RecognitionSchema.field(key), values);
        if (values == null || values.size() > 1 || values.stream().anyMatch(v -> v == null || !Set.of("yes", "no").contains(v)))
            throw ProcessingException.invalid("可单穿标记只能是 yes 或 no。");
        return List.copyOf(values);
    }
    public View edit(UUID id, Edit request) {
        if (request == null || request.revision() == null) throw ProcessingException.invalid("修改元信息需要当前 revision。");
        tx.executeWithoutResult(t -> {
            var r = row(id, true); checkRevision(r, request.revision()); var values = overrides(r.overrides());
            if (request.fields() != null) for (var e : request.fields().entrySet()) {
                values.put(e.getKey(), normalizeUserField(e.getKey(), e.getValue()));
            }
            if (request.resetFields() != null) for (String key : request.resetFields()) {
                if (!key.equals("canWearAlone")) RecognitionSchema.field(key);
                if (request.fields() != null && request.fields().containsKey(key)) throw ProcessingException.invalid("同一字段不能同时修改和恢复自动值。");
                values.remove(key);
            }
            jdbc.update("UPDATE garment SET overrides_json=?,revision=revision+1,updated_at_ms=? WHERE id=?", json.writeValueAsString(values), System.currentTimeMillis(), id.toString());
        });
        return get(id);
    }
    public View select(UUID id, SelectImage request) {
        if (request == null || request.revision() == null || request.assetId() == null) throw ProcessingException.invalid("选择图片需要 revision 和 assetId。");
        tx.executeWithoutResult(t -> {
            var r = row(id, true); checkRevision(r, request.revision());
            int count = jdbc.queryForObject("SELECT COUNT(*) FROM image_asset a JOIN workflow_job j ON a.job_id=j.id WHERE a.id=? AND j.garment_id=? AND a.kind<>'AI_PENDING'", Integer.class, request.assetId().toString(), id.toString());
            if (count != 1) throw ProcessingException.invalid("图片不属于此衣物。");
            jdbc.update("UPDATE garment SET display_asset_id=?,source_origin=CASE WHEN source_origin='PRESET' THEN 'USER_UPLOAD' ELSE source_origin END,display_user_selected=1,revision=revision+1,updated_at_ms=? WHERE id=?", request.assetId().toString(), System.currentTimeMillis(), id.toString());
            bumpQuickSelection(id);
        });
        return get(id);
    }

    private void bumpQuickSelection(UUID id){jdbc.update("UPDATE quick_intake q SET revision=revision+1 WHERE EXISTS(SELECT 1 FROM workflow_job j WHERE j.id=q.id AND j.garment_id=?)",id.toString());}
    public View confirm(UUID id, Confirm request) {
        if (request == null || request.revision() == null || request.assetId() == null)
            throw ProcessingException.invalid("确认入柜需要 revision 和 assetId。");
        tx.executeWithoutResult(t -> {
            var current = row(id, true); checkRevision(current, request.revision());
            if ("TRASHED".equals(current.status())) throw ProcessingException.invalid("回收站中的衣物不能直接确认入柜。");
            int blocked = jdbc.queryForObject("SELECT COUNT(*) FROM workflow_job WHERE garment_id=? AND error_json LIKE '%GARMENT_TARGET_UNCLEAR%' AND created_at_ms >= COALESCE((SELECT created_at_ms FROM workflow_job WHERE id=?),0)", Integer.class, id.toString(), current.applied());
            var assessment = current.automatic() == null ? null : json.readValue(current.automatic(), Recognition.Result.class);
            if (assessment != null && assessment.blocksImages()) blocked++;
            if (blocked > 0) throw new ProcessingException(HttpStatus.CONFLICT, "GARMENT_TARGET_UNCLEAR", "照片中的衣物数量或清晰度不适合确认入柜，请更换照片后重新录入。");
            int active = jdbc.queryForObject("SELECT COUNT(*) FROM workflow_job WHERE garment_id=? AND status IN ('QUEUED','RUNNING','CANCEL_REQUESTED')", Integer.class, id.toString());
            if (active > 0) throw new ProcessingException(HttpStatus.CONFLICT, "WORKFLOW_ACTIVE", "图片仍在处理中，请等待完成或取消任务后再确认。");
            var image = imageProcessing(current);
            if (image != null && image.stickerRequired() && !image.stickerReady()
                    && !(Boolean.TRUE.equals(request.allowIncompleteSticker()) && request.assetId().toString().equals(current.source())))
                throw new ProcessingException(HttpStatus.CONFLICT, "STICKER_NOT_READY", "贴纸尚未制作完成，请继续处理；如需先入柜，请明确选择暂用上传原图。");
            var values = overrides(current.overrides());
            if (request.fields() != null) for (var entry : request.fields().entrySet()) {
                values.put(entry.getKey(), normalizeUserField(entry.getKey(), entry.getValue()));
            }
            if (request.resetFields() != null) for (String key : request.resetFields()) {
                if (!key.equals("canWearAlone")) RecognitionSchema.field(key);
                if (request.fields() != null && request.fields().containsKey(key)) throw ProcessingException.invalid("同一字段不能同时修改和恢复自动值。");
                values.remove(key);
            }
            var asset = jdbc.query("SELECT a.kind,a.job_id FROM image_asset a JOIN workflow_job j ON a.job_id=j.id WHERE a.id=? AND j.garment_id=?",
                    (r,n) -> Map.entry(r.getString("kind"), r.getString("job_id")), request.assetId().toString(), id.toString());
            if (asset.isEmpty()) throw ProcessingException.invalid("图片不属于此衣物。");
            var chosen = asset.getFirst();
            if ("AI_PENDING".equals(chosen.getKey())) throw ProcessingException.invalid("这张图还没通过检查，不能选作展示图。");
            if (!"INPUT".equals(chosen.getKey())) {
                jdbc.update("UPDATE image_asset SET review_status='APPROVED',review_note=NULL,reviewed_at_ms=? WHERE id=?",
                        System.currentTimeMillis(), request.assetId().toString());
                jdbc.update("UPDATE workflow_job SET selected_asset_id=?,version=version+1,updated_at_ms=? WHERE id=?",
                        request.assetId().toString(), System.currentTimeMillis(), chosen.getValue());
            }
            long now = System.currentTimeMillis();
            String target = request.wanted() == null ? (WANTED.equals(current.status()) ? WANTED : "ACTIVE") : request.wanted() ? WANTED : "ACTIVE";
            jdbc.update("UPDATE garment SET overrides_json=?,display_asset_id=?,source_origin=CASE WHEN source_origin='PRESET' THEN 'USER_UPLOAD' ELSE source_origin END,display_user_selected=1,closet_status=?,restore_status=NULL,revision=revision+1,updated_at_ms=? WHERE id=?",
                    json.writeValueAsString(values), request.assetId().toString(), target, now, id.toString());
            if (WANTED.equals(target)) clearWantedMarkFields(id, now);
            bumpQuickSelection(id);
        });
        return get(id);
    }

    /**
     * Issue #197: 种草 → owned once bought (the record, pictures and details stay), or back to 种草 if it was marked by
     * mistake. Only garments already in the closet change; drafts are confirmed first and trashed ones restored first.
     */
    public View setOwned(UUID id, Long revision, boolean owned) {
        tx.executeWithoutResult(t -> {
            var current = row(id, true); checkRevision(current, revision == null ? -1 : revision);
            if (!KEPT.contains(current.status())) throw ProcessingException.invalid("DRAFT".equals(current.status()) ? "请先确认入柜，再标记是否已拥有。" : "回收站中的衣物请先恢复。");
            String target = owned ? "ACTIVE" : WANTED;
            if (target.equals(current.status())) return;
            long now = System.currentTimeMillis();
            jdbc.update("UPDATE garment SET closet_status=?,revision=revision+1,updated_at_ms=? WHERE id=?", target, now, id.toString());
            if (WANTED.equals(target)) clearWantedMarkFields(id, now);
        });
        return get(id);
    }

    /** Quick intake admits only drafts. Keep the status change and mark cleanup in the same transaction. */
    public void admitQuickIntake(UUID id) {
        tx.executeWithoutResult(t -> {
            int updated = jdbc.update("""
                    UPDATE garment SET closet_status=CASE WHEN EXISTS(
                        SELECT 1 FROM quick_intake q JOIN workflow_job j ON j.id=q.id WHERE j.garment_id=garment.id AND q.admit_wanted=TRUE
                    ) THEN 'WANTED' ELSE 'ACTIVE' END,revision=revision+1 WHERE id=? AND closet_status='DRAFT'
                    """, id.toString());
            if (updated != 0) clearWantedMarkFields(id, System.currentTimeMillis());
        });
    }

    private void clearWantedMarkFields(UUID id, long now) {
        jdbc.update("""
                UPDATE garment_user_mark SET purchase_price_minor=NULL,purchase_currency=NULL,purchase_date=NULL,
                    hold_status='NONE',hold_until=NULL,updated_at_ms=?
                WHERE garment_id=? AND (purchase_price_minor IS NOT NULL OR purchase_currency IS NOT NULL
                    OR purchase_date IS NOT NULL OR hold_status<>'NONE' OR hold_until IS NOT NULL)
                AND EXISTS(SELECT 1 FROM garment WHERE id=garment_user_mark.garment_id AND closet_status='WANTED')
                """, now, id.toString());
    }

    public View trash(UUID id, Long revision) {
        tx.executeWithoutResult(t -> {
            var current = row(id, true); checkRevision(current, revision == null ? -1 : revision);
            if ("TRASHED".equals(current.status())) return;
            int active = jdbc.queryForObject("SELECT COUNT(*) FROM workflow_job WHERE garment_id=? AND status IN ('QUEUED','RUNNING','CANCEL_REQUESTED')", Integer.class, id.toString());
            if (active > 0) throw new ProcessingException(HttpStatus.CONFLICT, "WORKFLOW_ACTIVE", "仍有图片任务在运行，请等待任务停止后再移入回收站。");
            long now = System.currentTimeMillis();
            jdbc.update("UPDATE garment SET restore_status=closet_status,closet_status='TRASHED',trashed_at_ms=?,revision=revision+1,updated_at_ms=? WHERE id=?", now, now, id.toString());
        });
        return get(id);
    }

    public View restore(UUID id, Long revision) {
        tx.executeWithoutResult(t -> {
            var current = row(id, true); checkRevision(current, revision == null ? -1 : revision);
            if (!"TRASHED".equals(current.status())) throw ProcessingException.invalid("只有回收站中的衣物可以恢复。");
            String target = current.restoreStatus() == null ? "ACTIVE" : current.restoreStatus();
            jdbc.update("UPDATE garment SET closet_status=?,restore_status=NULL,trashed_at_ms=NULL,revision=revision+1,updated_at_ms=? WHERE id=?", target, System.currentTimeMillis(), id.toString());
        });
        return get(id);
    }
    private void checkRevision(Row r, long version) {
        if (r.revision() != version) throw new ProcessingException(HttpStatus.CONFLICT, "GARMENT_VERSION_CONFLICT", "衣物信息已更新，请刷新后再保存；你的修改尚未提交。");
    }
    private Map<String, List<String>> overrides(String value) {
        var out = new LinkedHashMap<String, List<String>>();
        json.readTree(value).properties().forEach(e -> { var list = new ArrayList<String>(); e.getValue().forEach(v -> list.add(v.asText())); out.put(e.getKey(), list); });
        return out;
    }
    private static UUID uuid(String value) { return value == null ? null : UUID.fromString(value); }
}
