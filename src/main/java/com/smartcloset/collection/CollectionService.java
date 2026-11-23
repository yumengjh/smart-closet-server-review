package com.smartcloset.collection;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.inspiration.InspirationService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CollectionService {
    private static final int MAX_COLLECTIONS = 30;
    private static final int MAX_NAME_LENGTH = 12;
    private static final int MAX_ITEMS = 500;
    private static final String VIEW_SQL = """
            SELECT c.id, c.name, c.sort_order, c.created_at_ms, c.updated_at_ms,
                   (SELECT COUNT(*) FROM collection_item i WHERE i.collection_id=c.id AND i.kind='OUTFIT') AS outfit_count,
                   (SELECT COUNT(*) FROM collection_item i WHERE i.collection_id=c.id AND i.kind='INSPIRATION') AS inspiration_count,
                   (SELECT i.ref_id FROM collection_item i WHERE i.collection_id=c.id AND i.kind='INSPIRATION'
                    ORDER BY i.added_at_ms DESC, i.ref_id LIMIT 1) AS cover_inspiration
            FROM collection c WHERE c.owner_username=?
            """;

    /** coverThumbUrls：最近放入的至多 3 张图（体验改版：合集卡片叠成一摞）；coverOutfitId：只有搭配时由前端画搭配缩略图。 */
    public record View(UUID id, String name, int sortOrder, int outfitCount, int inspirationCount,
                       String coverThumbUrl, long createdAt, long updatedAt, List<String> coverThumbUrls, String coverOutfitId) {}
    public record ItemRef(String kind, UUID refId) {}
    public record Listing(List<View> items, int max) {}
    private record Items(int count, long latest, boolean containsRef) {}

    private final JdbcTemplate jdbc;
    private final boolean inspirationEnabled;

    public CollectionService(JdbcTemplate jdbc, @Value("${closet.inspiration.enabled:true}") boolean inspirationEnabled) {
        this.jdbc = jdbc;
        this.inspirationEnabled = inspirationEnabled;
    }

    public Listing list(String owner) {
        var items = jdbc.query(VIEW_SQL + " ORDER BY c.sort_order, c.created_at_ms, c.id", this::view, owner);
        return new Listing(items, MAX_COLLECTIONS);
    }

    @Transactional
    public View create(String owner, String name) {
        String cleaned = cleanName(name);
        lockOwner(owner);
        if (jdbc.queryForObject("SELECT COUNT(*) FROM collection WHERE owner_username=?", Integer.class, owner) >= MAX_COLLECTIONS) {
            throw new ProcessingException(HttpStatus.CONFLICT, "COLLECTION_LIMIT", "每个账号最多创建 30 个合集。");
        }
        requireNameAvailable(owner, cleaned, null);
        UUID id = UUID.randomUUID();
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO collection(id,owner_username,name,sort_order,created_at_ms,updated_at_ms) VALUES(?,?,?,0,?,?)",
                id.toString(), owner, cleaned, now, now);
        return new View(id, cleaned, 0, 0, 0, null, now, now, List.of(), null);
    }

    @Transactional
    public View update(String owner, UUID id, String name, Integer sortOrder) {
        String cleaned = name == null ? null : cleanName(name);
        lockOwner(owner);
        String collectionId = id.toString();
        var rows = jdbc.query(VIEW_SQL + " AND c.id=?", this::view, owner, collectionId);
        if (rows.isEmpty()) throw notFound();
        View current = rows.getFirst();
        String nextName = cleaned == null ? current.name() : cleaned;
        int nextSortOrder = sortOrder == null ? current.sortOrder() : sortOrder;
        if (nextName.equals(current.name()) && nextSortOrder == current.sortOrder()) return current;
        if (!nextName.equals(current.name())) requireNameAvailable(owner, nextName, collectionId);
        long now = System.currentTimeMillis();
        jdbc.update("UPDATE collection SET name=?, sort_order=?, updated_at_ms=? WHERE id=? AND owner_username=?",
                nextName, nextSortOrder, now, collectionId, owner);
        return new View(id, nextName, nextSortOrder, current.outfitCount(), current.inspirationCount(),
                current.coverThumbUrl(), current.createdAt(), now, current.coverThumbUrls(), current.coverOutfitId());
    }

    @Transactional
    public void delete(String owner, UUID id) {
        lockOwner(owner);
        if (jdbc.update("DELETE FROM collection WHERE id=? AND owner_username=?", id.toString(), owner) == 0) {
            throw notFound();
        }
    }

    @Transactional
    public void addItem(String owner, UUID id, String kind, UUID refId) {
        validateItem(kind, refId);
        lockOwner(owner);
        String collectionId = id.toString();
        String ref = refId.toString();
        requireCollection(owner, collectionId);
        requireReference(owner, kind, ref);
        var items = jdbc.queryForObject("""
                SELECT COUNT(*), COALESCE(MAX(added_at_ms), 0), COUNT(CASE WHEN kind=? AND ref_id=? THEN 1 END)
                FROM collection_item WHERE collection_id=?
                """, (rs, n) -> new Items(rs.getInt(1), rs.getLong(2), rs.getInt(3) != 0), kind, ref, collectionId);
        if (items.containsRef()) return;
        if (items.count() >= MAX_ITEMS) {
            throw new ProcessingException(HttpStatus.CONFLICT, "COLLECTION_ITEM_LIMIT", "每个合集最多放入 500 项。");
        }
        long addedAt = Math.max(System.currentTimeMillis(), items.latest() + 1);
        jdbc.update("INSERT INTO collection_item(collection_id,kind,ref_id,added_at_ms) VALUES(?,?,?,?)",
                collectionId, kind, ref, addedAt);
    }

    /** 从合集这一侧一次放入或移出多项（体验改版：合集页“添加”与多选移出）。全部成功或全部不变。 */
    @Transactional
    public void addItems(String owner, UUID id, List<ItemRef> refs) {
        if (refs == null || refs.isEmpty() || refs.size() > 100) throw ProcessingException.invalid("一次放入 1～100 项。");
        for (var ref : refs) addItem(owner, id, ref.kind(), ref.refId());
    }

    @Transactional
    public void removeItems(String owner, UUID id, List<ItemRef> refs) {
        if (refs == null || refs.isEmpty() || refs.size() > 500) throw ProcessingException.invalid("一次移出 1～500 项。");
        for (var ref : refs) removeItem(owner, id, ref.kind(), ref.refId());
    }

    @Transactional
    public void removeItem(String owner, UUID id, String kind, UUID refId) {
        validateItem(kind, refId);
        lockOwner(owner);
        String collectionId = id.toString();
        requireCollection(owner, collectionId);
        jdbc.update("DELETE FROM collection_item WHERE collection_id=? AND kind=? AND ref_id=?",
                collectionId, kind, refId.toString());
    }

    private View view(ResultSet rs, int rowNumber) throws SQLException {
        String id = rs.getString("id");
        var covers = inspirationEnabled ? jdbc.queryForList(
                "SELECT ref_id FROM collection_item WHERE collection_id=? AND kind='INSPIRATION' ORDER BY added_at_ms DESC, ref_id LIMIT 3",
                String.class, id).stream().map(this::coverThumbUrl).toList() : List.<String>of();
        var outfit = jdbc.queryForList(
                "SELECT ref_id FROM collection_item WHERE collection_id=? AND kind='OUTFIT' ORDER BY added_at_ms DESC, ref_id LIMIT 1",
                String.class, id).stream().findFirst().orElse(null);
        return new View(UUID.fromString(id), rs.getString("name"), rs.getInt("sort_order"),
                rs.getInt("outfit_count"), rs.getInt("inspiration_count"), coverThumbUrl(rs.getString("cover_inspiration")),
                rs.getLong("created_at_ms"), rs.getLong("updated_at_ms"), covers, outfit);
    }

    private String coverThumbUrl(String inspirationId) {
        // When there is no inspiration cover, the client can draw a thumbnail from its outfit scene.
        return inspirationEnabled && inspirationId != null ? InspirationService.PATH + "/" + inspirationId + "/thumb" : null;
    }

    private void lockOwner(String owner) {
        // Inspiration deletion also takes this lock before deleting memberships.
        jdbc.queryForObject("SELECT username FROM closet_user WHERE username=? FOR UPDATE", String.class, owner);
    }

    private void requireCollection(String owner, String id) {
        if (!jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM collection WHERE id=? AND owner_username=?)", Boolean.class, id, owner)) {
            throw notFound();
        }
    }

    private void requireNameAvailable(String owner, String name, String currentId) {
        var matching = jdbc.query("SELECT id FROM collection WHERE owner_username=? AND name=?", (rs, n) -> rs.getString(1), owner, name);
        if (!matching.isEmpty() && !matching.getFirst().equals(currentId)) {
            throw new ProcessingException(HttpStatus.CONFLICT, "COLLECTION_NAME_TAKEN", "已经有同名合集了。");
        }
    }

    private void requireReference(String owner, String kind, String refId) {
        if ("OUTFIT".equals(kind)) {
            // Outfit deletion locks this same row before deleting memberships.
            var outfits = jdbc.query("SELECT id FROM outfit WHERE id=? AND owner_username=? FOR UPDATE",
                    (rs, n) -> rs.getString(1), refId, owner);
            if (outfits.isEmpty()) throw new ProcessingException(HttpStatus.NOT_FOUND, "OUTFIT_NOT_FOUND", "没有找到这套搭配。");
        } else if (!inspirationEnabled || !jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM inspiration WHERE id=? AND owner_username=? AND (reject_reason IS NULL OR reject_reason<>'MINOR_LIKELY'))", Boolean.class, refId, owner)) {
            throw new ProcessingException(HttpStatus.NOT_FOUND, "INSPIRATION_NOT_FOUND", "没有找到这条穿搭收藏。");
        }
    }

    private static ProcessingException notFound() {
        return new ProcessingException(HttpStatus.NOT_FOUND, "COLLECTION_NOT_FOUND", "没有找到这个合集。");
    }

    private static String cleanName(String value) {
        String name = value == null ? "" : value.strip();
        if (name.isEmpty() || name.length() > MAX_NAME_LENGTH) {
            throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "合集名称须为 1–12 个字。");
        }
        return name;
    }

    private static void validateItem(String kind, UUID refId) {
        if (refId == null || !("OUTFIT".equals(kind) || "INSPIRATION".equals(kind))) {
            throw new ProcessingException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "请提供有效的合集项目类型和编号。");
        }
    }
}
