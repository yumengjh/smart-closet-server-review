package com.smartcloset.outfit;

import com.smartcloset.image.ProcessingException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Repository
public class OutfitRepository {
    public static final int SCENE_VERSION = 2;
    private static final double BOARD_WIDTH = 1080;
    private static final double BOARD_HEIGHT = 1350;
    private static final Set<String> ROLES = Set.of("TOP", "OUTER", "BOTTOM", "ONE_PIECE", "SHOES", "HAT", "BAG", "ACCESSORY", "OTHER");

    public record ItemWrite(UUID garmentId, UUID assetId, String role, double x, double y,
                            double width, double height, double rotation, int zIndex, String garmentLabel,
                            double cropX, double cropY, double cropWidth, double cropHeight,
                            UUID elementId, String kind, String stickerId, Integer stickerVersion, Boolean flipX, Boolean freeStretch) {}
    public record SceneWrite(int version, List<ItemWrite> elements) {}
    public record Item(UUID garmentId, UUID assetId, String role, double x, double y, double width,
                       double height, double rotation, int zIndex, String garmentLabel, long garmentRevision,
                       String assetUrl, int imageWidth, int imageHeight, String assetKind,
                       String garmentStatus, boolean garmentChanged, boolean imageChanged,
                       double cropX, double cropY, double cropWidth, double cropHeight,
                            UUID elementId, String kind, String stickerId, Integer stickerVersion, Boolean flipX, Boolean freeStretch) {}
    public record Scene(int version, List<Item> elements) {}
    public record View(UUID id, String name, long revision, long createdAtMs, long updatedAtMs, Scene scene,
                       boolean favorite, List<UUID> collectionIds, UUID inspirationId) {
        public View(UUID id, String name, long revision, long createdAtMs, long updatedAtMs, Scene scene) {
            this(id, name, revision, createdAtMs, updatedAtMs, scene, false, List.of(), null);
        }
    }
    public record Favorite(UUID id, boolean favorite) {}
    public record SaveRequest(Long revision, String name, SceneWrite scene, String recommendationLogId) {
        public SaveRequest(Long revision, String name, SceneWrite scene) { this(revision, name, scene, null); }
    }
    private record OutfitRow(UUID id, String name, long revision, long created, long updated, String sceneJson,
                             boolean favorite, UUID inspirationId) {}
    private record AssetRow(String owner, String status, String displayAssetId, long garmentRevision,
                            String jobId, String fileName, int width, int height, String kind) {}

    private static final String OUTFIT_COLUMNS = "id,name,revision,created_at_ms,updated_at_ms,scene_json,favorite,inspiration_id";

    /**
     * A scene element may use an image of the user's own workflow, or the read-only shared image of a preset the user imported
     * (#166: imported copies have no workflow of their own). Never any other user's image or a preset that was not imported.
     */
    private static final String ASSET_SQL = "SELECT g.owner_username,g.closet_status,g.display_asset_id,g.revision,j.id,a.file_name,a.width,a.height,a.kind "
            + "FROM garment g JOIN image_asset a ON a.id=? JOIN workflow_job j ON j.id=a.job_id "
            + "WHERE g.id=? AND g.owner_username=? AND (j.garment_id=g.id OR (g.preset_id IS NOT NULL AND j.owner_username='" + com.smartcloset.security.PresetOwner.USERNAME + "' "
            + "AND a.id IN (g.source_asset_id,g.display_asset_id,(SELECT p.display_asset_id FROM preset_garment p WHERE p.id=g.preset_id))))";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final PersonStickerCatalog stickers;

    public OutfitRepository(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager manager, PersonStickerCatalog stickers) {
        this.jdbc = jdbc;
        this.stickers = stickers;
        this.json = json;
        this.tx = new TransactionTemplate(manager);
    }

    public List<View> list(String owner) {
        return list(owner, null, null);
    }

    public List<View> list(String owner, Boolean favorite, UUID collection) {
        var sql = new StringBuilder("SELECT " + OUTFIT_COLUMNS + " FROM outfit o WHERE owner_username=?");
        var args = new ArrayList<Object>();
        args.add(owner);
        if (favorite != null) {
            sql.append(" AND favorite=?");
            args.add(favorite);
        }
        if (collection != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM collection_item i JOIN collection c ON c.id=i.collection_id"
                    + " WHERE c.id=? AND c.owner_username=o.owner_username AND i.kind='OUTFIT' AND i.ref_id=o.id)");
            args.add(collection.toString());
        }
        sql.append(" ORDER BY updated_at_ms DESC,id DESC");
        return views(jdbc.query(sql.toString(), OutfitRepository::outfitRow, args.toArray()), owner);
    }

    public Map<String, List<UUID>> inspirationOutfitIds(String owner, List<String> inspirationIds) {
        if (inspirationIds.isEmpty()) return Map.of();
        var args = new ArrayList<String>(inspirationIds.size() + 1);
        args.add(owner);
        args.addAll(inspirationIds);
        var result = new HashMap<String, List<UUID>>();
        String placeholders = String.join(",", Collections.nCopies(inspirationIds.size(), "?"));
        jdbc.query("SELECT inspiration_id,id FROM outfit WHERE owner_username=? AND inspiration_id IN ("
                + placeholders + ") ORDER BY updated_at_ms DESC,id DESC", rs -> {
            result.computeIfAbsent(rs.getString("inspiration_id"), ignored -> new ArrayList<>())
                    .add(UUID.fromString(rs.getString("id")));
        }, args.toArray());
        return result;
    }

    public Favorite setFavorite(UUID id, String owner, boolean favorite) {
        if (jdbc.update("UPDATE outfit SET favorite=? WHERE id=? AND owner_username=?", favorite, id.toString(), owner) != 1)
            throw notFound();
        return new Favorite(id, favorite);
    }

    public View get(UUID id, String owner) {
        return find(id, owner, false);
    }

    public void validatePreview(SceneWrite scene, String owner) {
        if (scene == null || scene.elements() == null) throw ProcessingException.invalid("缺少画板内容。");
        if (scene.elements().isEmpty() && scene.version() == SCENE_VERSION) return;
        validateRequest(new SaveRequest(null, "临时搭台", scene), true);
        snapshot(scene, owner);
    }

    public Scene previewSnapshot(SceneWrite scene, String owner) {
        validatePreview(scene, owner);
        return scene.elements().isEmpty() ? new Scene(SCENE_VERSION, List.of()) : snapshot(scene, owner);
    }

    public View create(SaveRequest request, String owner) {
        return create(request, owner, null);
    }

    public View create(SaveRequest request, String owner, UUID inspirationId) {
        validateRequest(request, true);
        return tx.execute(status -> {
            String sourceId = inspirationId == null ? null : inspirationId.toString();
            if (sourceId != null) validateInspirationSource(owner, sourceId);
            UUID id = UUID.randomUUID();
            long now = System.currentTimeMillis();
            String name = cleanName(request.name());
            Scene scene = snapshot(request.scene(), owner);
            if (sourceId == null && request.recommendationLogId() != null) {
                UUID existing = sameRecommendation(owner, request.recommendationLogId(), scene);
                if (existing != null) return get(existing, owner);
            }
            jdbc.update("INSERT INTO outfit(id,owner_username,name,scene_version,scene_json,revision,created_at_ms,updated_at_ms,inspiration_id) VALUES(?,?,?,?,?,0,?,?,?)",
                    id.toString(), owner, name, SCENE_VERSION, json.writeValueAsString(scene), now, now, sourceId);
            recommendationSource(id, owner, request.recommendationLogId());
            return new View(id, name, 0, now, now, scene, false, List.of(), inspirationId);
        });
    }

    public View update(UUID id, SaveRequest request, String owner) {
        validateRequest(request, false);
        return tx.execute(status -> {
            OutfitRow current = row(id, owner, true);
            if (!Objects.equals(request.revision(), current.revision())) throw conflict();
            Scene scene = snapshot(request.scene(), owner);
            String name = cleanName(request.name());
            long now = System.currentTimeMillis();
            int changed = jdbc.update("UPDATE outfit SET name=?,scene_version=?,scene_json=?,revision=revision+1,updated_at_ms=? WHERE id=? AND owner_username=? AND revision=?",
                    name, SCENE_VERSION, json.writeValueAsString(scene), now, id.toString(), owner, current.revision());
            if (changed != 1) throw conflict();
            recommendationSource(id, owner, request.recommendationLogId());
            return new View(id, name, current.revision() + 1, current.created(), now, scene, current.favorite(),
                    collectionIds(owner, List.of(current)).getOrDefault(id, List.of()), current.inspirationId());
        });
    }

    private void validateInspirationSource(String owner, String inspirationId) {
        // Serialize validation and saving with inspiration deletion and minor rejection.
        jdbc.queryForObject("SELECT username FROM closet_user WHERE username=? FOR UPDATE", String.class, owner);
        int visible = jdbc.queryForObject("""
                SELECT COUNT(*) FROM inspiration WHERE owner_username=? AND id=?
                AND (reject_reason IS NULL OR reject_reason<>'MINOR_LIKELY')
                """, Integer.class, owner, inspirationId);
        if (visible == 0) {
            throw new ProcessingException(HttpStatus.NOT_FOUND, "INSPIRATION_NOT_FOUND", "没有找到这条穿搭收藏。");
        }
    }

    /**
     * #309：同一条推荐保存过、衣物集合相同的搭配（网络慢时连点「穿上看看」、多个标签页、重试）。锁住账号行让并发的新建排队，
     * 后到的直接复用先建的那套。只看带推荐来源的新建；画板里手动新建的搭配可以有意存两份。
     */
    private UUID sameRecommendation(String owner, String logId, Scene scene) {
        jdbc.queryForObject("SELECT username FROM closet_user WHERE username=? FOR UPDATE", String.class, owner);
        var wanted = garmentSet(scene);
        var rows = jdbc.query("SELECT id,scene_json FROM outfit WHERE owner_username=? AND recommendation_log_id=? ORDER BY created_at_ms",
                (rs, n) -> new String[] {rs.getString(1), rs.getString(2)}, owner, logId);
        for (String[] row : rows)
            if (wanted.equals(garmentSet(json.readValue(row[1], Scene.class)))) return UUID.fromString(row[0]);
        return null;
    }

    private static java.util.Set<UUID> garmentSet(Scene scene) {
        var ids = new java.util.HashSet<UUID>();
        for (Item item : scene.elements()) if (item.garmentId() != null) ids.add(item.garmentId());
        return ids;
    }

    private void recommendationSource(UUID outfitId, String owner, String logId) {
        if (logId == null) return;
        if (jdbc.queryForObject("SELECT COUNT(*) FROM recommendation_log WHERE id=? AND owner_username=?", Integer.class, logId, owner) != 1)
            throw ProcessingException.invalid("推荐来源不属于当前账号。");
        jdbc.update("UPDATE outfit SET recommendation_log_id=? WHERE id=? AND owner_username=?", logId, outfitId.toString(), owner);
    }

    /**
     * 回收站彻底删除：把这件衣物从该账号所有已保存搭配里移除，其余单品与画板位置不变；移空的搭配也保留，由用户自己删。
     * 只升 revision（打开着的编辑器会提示冲突），不改 updated_at_ms，搭配列表顺序不变。须在调用方的事务里执行。
     * Returns how many outfits changed.
     */
    public int forgetGarment(String owner, UUID garmentId) {
        String id = garmentId.toString();
        var rows = jdbc.query("SELECT id,scene_json FROM outfit WHERE owner_username=? AND scene_json LIKE ? FOR UPDATE",
                (rs, n) -> new String[] {rs.getString(1), rs.getString(2)}, owner, "%" + id + "%");
        int changed = 0;
        for (String[] row : rows) {
            Scene scene = json.readValue(row[1], Scene.class);
            var kept = scene.elements().stream().filter(item -> !garmentId.equals(item.garmentId())).toList();
            if (kept.size() == scene.elements().size()) continue;
            changed += jdbc.update("UPDATE outfit SET scene_json=?,revision=revision+1 WHERE id=? AND owner_username=?",
                    json.writeValueAsString(new Scene(scene.version(), kept)), row[0], owner);
        }
        return changed;
    }

    public void delete(UUID id, Long revision, String owner) {
        tx.executeWithoutResult(status -> {
            OutfitRow current = row(id, owner, true);
            if (revision == null || revision != current.revision()) throw conflict();
            jdbc.update("DELETE FROM collection_item WHERE kind='OUTFIT' AND ref_id=?", id.toString());
            jdbc.update("DELETE FROM outfit WHERE id=? AND owner_username=? AND revision=?", id.toString(), owner, revision);
        });
    }

    private View find(UUID id, String owner, boolean lock) {
        return view(row(id, owner, lock), owner);
    }

    private OutfitRow row(UUID id, String owner, boolean lock) {
        String sql = "SELECT " + OUTFIT_COLUMNS + " FROM outfit WHERE id=? AND owner_username=?" + (lock ? " FOR UPDATE" : "");
        var rows = jdbc.query(sql, OutfitRepository::outfitRow, id.toString(), owner);
        if (rows.isEmpty()) throw notFound();
        return rows.getFirst();
    }

    private static OutfitRow outfitRow(ResultSet rs, int rowNumber) throws SQLException {
        String inspirationId = rs.getString("inspiration_id");
        return new OutfitRow(UUID.fromString(rs.getString("id")), rs.getString("name"), rs.getLong("revision"),
                rs.getLong("created_at_ms"), rs.getLong("updated_at_ms"), rs.getString("scene_json"),
                rs.getBoolean("favorite"), inspirationId == null ? null : UUID.fromString(inspirationId));
    }

    private static ProcessingException notFound() {
        return new ProcessingException(HttpStatus.NOT_FOUND, "OUTFIT_NOT_FOUND", "没有找到这套搭配。");
    }

    private View view(OutfitRow row, String owner) { return views(List.of(row), owner).getFirst(); }

    /**
     * Issue #198: the current state of every garment image in these outfits comes from one query (the same conditions as
     * ASSET_SQL per pair), instead of one query per element of every outfit in the list.
     */
    private List<View> views(List<OutfitRow> rows, String owner) {
        var scenes = new ArrayList<Scene>(rows.size());
        for (var row : rows) {
            try { scenes.add(json.readValue(row.sceneJson(), Scene.class)); }
            catch (JacksonException exception) {
                throw new ProcessingException(HttpStatus.INTERNAL_SERVER_ERROR, "OUTFIT_DATA_INVALID", "搭配数据暂时无法读取。");
            }
        }
        var current = currentAssets(scenes, owner);
        var memberships = collectionIds(owner, rows);
        var out = new ArrayList<View>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            out.add(new View(row.id(), row.name(), row.revision(), row.created(), row.updated(),
                    refreshStatus(scenes.get(i), owner, current), row.favorite(),
                    memberships.getOrDefault(row.id(), List.of()), row.inspirationId()));
        }
        return out;
    }

    private Map<UUID, List<UUID>> collectionIds(String owner, List<OutfitRow> rows) {
        if (rows.isEmpty()) return Map.of();
        var args = new ArrayList<Object>(rows.size() + 1);
        args.add(owner);
        rows.forEach(row -> args.add(row.id().toString()));
        var memberships = new HashMap<UUID, List<UUID>>();
        jdbc.query("SELECT i.ref_id,c.id FROM collection_item i JOIN collection c ON c.id=i.collection_id"
                + " WHERE c.owner_username=? AND i.kind='OUTFIT' AND i.ref_id IN ("
                + String.join(",", Collections.nCopies(rows.size(), "?")) + ") ORDER BY c.sort_order,c.id", rs -> {
                    UUID id = UUID.fromString(rs.getString(1));
                    memberships.computeIfAbsent(id, ignored -> new ArrayList<>()).add(UUID.fromString(rs.getString(2)));
                }, args.toArray());
        return memberships;
    }
    private static String pair(UUID garmentId, UUID assetId) { return garmentId + "|" + assetId; }
    private Map<String, AssetRow> currentAssets(List<Scene> scenes, String owner) {
        var garments = new LinkedHashSet<String>(); var assets = new LinkedHashSet<String>();
        for (var scene : scenes) for (var item : scene.elements()) if (!"PERSON_PART".equals(item.kind())) {
            garments.add(item.garmentId().toString()); assets.add(item.assetId().toString());
        }
        var out = new HashMap<String, AssetRow>();
        if (garments.isEmpty()) return out;
        var args = new ArrayList<Object>(assets); args.addAll(garments); args.add(owner);
        jdbc.query("SELECT g.id,a.id,g.owner_username,g.closet_status,g.display_asset_id,g.revision,j.id,a.file_name,a.width,a.height,a.kind "
                + "FROM garment g JOIN image_asset a ON a.id IN (" + String.join(",", Collections.nCopies(assets.size(), "?")) + ") JOIN workflow_job j ON j.id=a.job_id "
                + "WHERE g.id IN (" + String.join(",", Collections.nCopies(garments.size(), "?")) + ") AND g.owner_username=? AND (j.garment_id=g.id OR (g.preset_id IS NOT NULL AND j.owner_username='" + com.smartcloset.security.PresetOwner.USERNAME + "' "
                + "AND a.id IN (g.source_asset_id,g.display_asset_id,(SELECT p.display_asset_id FROM preset_garment p WHERE p.id=g.preset_id))))",
                rs -> { out.put(rs.getString(1) + "|" + rs.getString(2), new AssetRow(rs.getString(3), rs.getString(4), rs.getString(5), rs.getLong(6),
                        rs.getString(7), rs.getString(8), rs.getInt(9), rs.getInt(10), rs.getString(11))); }, args.toArray());
        return out;
    }

    private Scene snapshot(SceneWrite scene, String owner) {
        var result = new ArrayList<Item>(scene.elements().size());
        for (ItemWrite item : scene.elements()) {
            if ("PERSON_PART".equals(item.kind())) {
                var part = stickers.part(item.stickerId(), item.stickerVersion());
                result.add(new Item(null, null, "OTHER", item.x(), item.y(), item.width(), item.height(), item.rotation(), item.zIndex(),
                        part.label(), 0, part.url(), part.width(), part.height(), "PERSON_PART", null, false, false,
                        item.cropX(), item.cropY(), item.cropWidth(), item.cropHeight(), item.elementId(), "PERSON_PART", part.id(), part.version(), Boolean.TRUE.equals(item.flipX()), Boolean.TRUE.equals(item.freeStretch())));
                continue;
            }
            AssetRow asset = jdbc.query(ASSET_SQL,
                    (rs, n) -> new AssetRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                            rs.getString(5), rs.getString(6), rs.getInt(7), rs.getInt(8), rs.getString(9)),
                    item.assetId().toString(), item.garmentId().toString(), owner).stream().findFirst()
                    .orElseThrow(() -> new ProcessingException(HttpStatus.NOT_FOUND, "OUTFIT_ASSET_NOT_FOUND", "搭配中的衣物图片已不可用，请重新选择。"));
            // 种草衣物可以放进搭配（看看买了怎么搭、拿去做上身图）；推荐与“今天穿了”仍只认已拥有。
            if (!"ACTIVE".equals(asset.status()) && !com.smartcloset.garment.GarmentRepository.WANTED.equals(asset.status()))
                throw new ProcessingException(HttpStatus.CONFLICT, "OUTFIT_GARMENT_NOT_ACTIVE", "只能把衣柜里的衣物加入搭配。");
            String assetUrl = "/api/workflows/" + asset.jobId() + "/files/" + asset.fileName();
            result.add(new Item(item.garmentId(), item.assetId(), item.role(), item.x(), item.y(), item.width(), item.height(),
                    item.rotation(), item.zIndex(), item.garmentLabel().strip(), asset.garmentRevision(), assetUrl,
                    asset.width(), asset.height(), asset.kind(), asset.status(), false, false,
                    item.cropX(), item.cropY(), item.cropWidth(), item.cropHeight(),
                    item.elementId() == null ? item.garmentId() : item.elementId(), "GARMENT", null, 0, Boolean.TRUE.equals(item.flipX()), Boolean.TRUE.equals(item.freeStretch())));
        }
        return new Scene(SCENE_VERSION, List.copyOf(result));
    }

    private Scene refreshStatus(Scene stored, String owner, Map<String, AssetRow> assets) {
        var result = new ArrayList<Item>(stored.elements().size());
        for (Item item : stored.elements()) {
            if ("PERSON_PART".equals(item.kind())) {
                var part = stickers.part(item.stickerId(), item.stickerVersion());
                result.add(new Item(null, null, "OTHER", item.x(), item.y(), item.width(), item.height(), item.rotation(), item.zIndex(),
                        part.label(), 0, part.url(), part.width(), part.height(), "PERSON_PART", null, false, false,
                        item.cropX(), item.cropY(), item.cropWidth(), item.cropHeight(), item.elementId(), "PERSON_PART", part.id(), part.version(), Boolean.TRUE.equals(item.flipX()), Boolean.TRUE.equals(item.freeStretch())));
                continue;
            }
            AssetRow current = Optional.ofNullable(assets.get(pair(item.garmentId(), item.assetId())))
                    .orElseThrow(() -> new ProcessingException(HttpStatus.NOT_FOUND, "OUTFIT_ASSET_NOT_FOUND", "搭配中的衣物图片已不可用，请重新选择。"));
            result.add(new Item(item.garmentId(), item.assetId(), item.role(), item.x(), item.y(), item.width(), item.height(),
                    item.rotation(), item.zIndex(), item.garmentLabel(), item.garmentRevision(), item.assetUrl(),
                    item.imageWidth(), item.imageHeight(), item.assetKind(), current.status(),
                    current.garmentRevision() != item.garmentRevision(),
                    current.garmentRevision() != item.garmentRevision() && !current.displayAssetId().equals(item.assetId().toString()),
                    item.cropX(), item.cropY(), item.cropWidth(), item.cropHeight(),
                    item.elementId() == null ? item.garmentId() : item.elementId(), "GARMENT", null, 0, Boolean.TRUE.equals(item.flipX()), Boolean.TRUE.equals(item.freeStretch())));
        }
        return new Scene(stored.version(), List.copyOf(result));
    }

    private void validateRequest(SaveRequest request, boolean create) {
        if (request == null || request.scene() == null || request.scene().elements() == null)
            throw ProcessingException.invalid("搭配需要名称和画板内容。");
        if (create && request.revision() != null || !create && request.revision() == null)
            throw ProcessingException.invalid("搭配版本信息不正确，请刷新后重试。");
        String name = request.name() == null ? "" : request.name().strip();
        if (name.isBlank() || name.length() > 100) throw ProcessingException.invalid("搭配名称需为 1 到 100 个字符。");
        SceneWrite scene = request.scene();
        if ((scene.version() != 1 && scene.version() != SCENE_VERSION) || scene.elements().isEmpty() || scene.elements().size() > 64)
            throw ProcessingException.invalid("画板需包含 1 到 64 张贴纸，最多 32 件衣物。");
        var garmentIds = new HashSet<UUID>();
        var elementIds = new HashSet<UUID>();
        var layers = new HashSet<Integer>();
        int garmentCount = 0;
        for (ItemWrite item : scene.elements()) {
            if (item == null) throw ProcessingException.invalid("贴纸内容不正确。");
            boolean person = "PERSON_PART".equals(item.kind());
            if (scene.version() == 2) {
                if (!(person || "GARMENT".equals(item.kind())) || item.elementId() == null || !elementIds.add(item.elementId()))
                    throw ProcessingException.invalid("贴纸类型或实例编号不正确。");
                if (item.zIndex() < 0 || item.zIndex() >= scene.elements().size() || !layers.add(item.zIndex()))
                    throw ProcessingException.invalid("贴纸图层顺序不正确。");
            } else if (item.kind() != null && !"GARMENT".equals(item.kind())) throw ProcessingException.invalid("旧版画板只支持衣物。");
            if (person) {
                if (item.garmentId() != null || item.assetId() != null) throw ProcessingException.invalid("人物贴纸不能关联衣物。");
                if (item.stickerVersion() == null) throw ProcessingException.invalid("人物素材版本不能为空。先重新选择素材。");
                stickers.part(item.stickerId(), item.stickerVersion());
            } else {
                if (item.garmentId() == null || item.assetId() == null || (scene.version() == 1 && !garmentIds.add(item.garmentId())))
                    throw ProcessingException.invalid("衣物资源或编号不正确。");
                if (++garmentCount > 32) throw ProcessingException.invalid("最多加入 32 件衣物。");
                if (item.stickerId() != null || (item.stickerVersion() != null && item.stickerVersion() != 0)) throw ProcessingException.invalid("衣物不能关联人物素材。");
            }
            if (item.role() == null || !ROLES.contains(item.role())) throw ProcessingException.invalid("衣物分组不正确。");
            if (!Double.isFinite(item.x()) || !Double.isFinite(item.y()) || !Double.isFinite(item.width())
                    || !Double.isFinite(item.height()) || !Double.isFinite(item.rotation())
                    || !Double.isFinite(item.cropX()) || !Double.isFinite(item.cropY())
                    || !Double.isFinite(item.cropWidth()) || !Double.isFinite(item.cropHeight())
                    || item.x() < 0 || item.x() > BOARD_WIDTH || item.y() < 0 || item.y() > BOARD_HEIGHT
                    || item.width() < 24 || item.width() > BOARD_WIDTH * 2
                    || item.height() < 24 || item.height() > BOARD_HEIGHT * 2
                    || item.cropX() < 0 || item.cropY() < 0 || item.cropWidth() <= 0 || item.cropHeight() <= 0
                    || item.cropX() + item.cropWidth() > 1.000001 || item.cropY() + item.cropHeight() > 1.000001
                    || Math.abs(item.rotation()) > 360
                    || item.garmentLabel() == null || item.garmentLabel().isBlank() || item.garmentLabel().length() > 120)
                throw ProcessingException.invalid("画板中的贴纸位置或尺寸不正确。");
        }
    }

    private static String cleanName(String name) {
        return name.strip();
    }

    private static ProcessingException conflict() {
        return new ProcessingException(HttpStatus.CONFLICT, "OUTFIT_VERSION_CONFLICT", "这套搭配已在另一处更新；你的修改尚未提交。请重新加载或另存副本。");
    }
}
