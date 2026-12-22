package com.smartcloset.garment;

import static org.junit.jupiter.api.Assertions.*;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.outfit.OutfitRepository;
import com.smartcloset.recommend.Intent;
import com.smartcloset.recommend.RecommendationService;
import com.smartcloset.security.ClosetAccountService;
import com.smartcloset.semantic.GarmentSearchService;
import com.smartcloset.semantic.GarmentSearchService.Ownership;
import com.smartcloset.similar.SimilarGarments;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

/** Issue #197 (种草衣物设计): WANTED garments stay in the closet and search, never in recommendations or counts. */
@SpringBootTest(properties = {"spring.config.import=optional:file:./target/no-local-secrets.yml", "closet.model-path=target/absent-wanted-model.onnx",
    "closet.embedding-model-path=target/absent-embedding.onnx"})
class WantedGarmentsTest {
    @TempDir static Path storage;
    @DynamicPropertySource static void configure(DynamicPropertyRegistry registry) { registry.add("closet.storage-dir", () -> storage.toString()); }
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired ClosetAccountService accounts;
    @Autowired GarmentRepository garments;
    @Autowired ClosetSummaryService summaries;
    @Autowired GarmentSearchService search;
    @Autowired RecommendationService recommendations;
    @Autowired ClosetPreferences preferences;
    @Autowired SimilarGarments similar;
    @Autowired OutfitRepository outfits;

    record Fixture(UUID id, UUID asset) {}

    private Fixture garment(String owner, String status, String name, String category, String color) {
        long now = System.currentTimeMillis();
        String id = UUID.randomUUID().toString(), job = UUID.randomUUID().toString(), asset = UUID.randomUUID().toString();
        db.update("INSERT INTO workflow_job(id,fingerprint,status,created_at_ms,updated_at_ms,request_json,requires_review,version,owner_username) VALUES(?,?,'SUCCEEDED',?,?,'{}',0,0,?)", job, job, now, now, owner);
        db.update("INSERT INTO image_asset(id,job_id,file_name,sha256,byte_size,width,height,kind,review_status,created_at_ms) VALUES(?,?,'input.png','fixture',1,64,96,'INPUT','APPROVED',?)", asset, job, now);
        db.update("INSERT INTO garment(id,source_asset_id,display_asset_id,source_origin,overrides_json,display_user_selected,revision,created_at_ms,updated_at_ms,owner_username,closet_status,name) VALUES(?,?,?,'USER_UPLOAD',?,0,0,?,?,?,?,?)",
            id, asset, asset, json.writeValueAsString(Map.of("category", List.of(category), "primaryColor", List.of(color), "styles", List.of("休闲"), "seasons", List.of("春", "秋"))), now, now, owner, status, name);
        db.update("UPDATE workflow_job SET garment_id=? WHERE id=?", id, job);
        return new Fixture(UUID.fromString(id), UUID.fromString(asset));
    }

    private String account() {
        String owner = "wanted-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.create(owner, "wanted-test-password", "USER");
        return owner;
    }

    private Set<String> ids(GarmentRepository.ClosetPage page) { var out = new HashSet<String>(); page.items().forEach(v -> out.add(v.name())); return out; }

    @Test void wantedGarmentsGoIntoSavedOutfitsButNotIntoWearLogs() {
        String owner = account();
        var owned = garment(owner, "ACTIVE", "白T", "T恤", "白色");
        var wanted = garment(owner, "WANTED", "种草的半裙", "半身裙", "黑色");
        var items = new ArrayList<OutfitRepository.ItemWrite>();
        for (var f : List.of(owned, wanted)) items.add(new OutfitRepository.ItemWrite(f.id(), f.asset(), "OTHER", 300, 400, 300, 400, 0, items.size(), "测试衣物",
            0, 0, 1, 1, UUID.randomUUID(), "GARMENT", null, null, false, false));
        var saved = outfits.create(new OutfitRepository.SaveRequest(null, "买了怎么搭", new OutfitRepository.SceneWrite(2, items)), owner);
        assertEquals(List.of("ACTIVE", "WANTED"), outfits.get(saved.id(), owner).scene().elements().stream().map(OutfitRepository.Item::garmentStatus).toList());
        var refused = assertThrows(ProcessingException.class, () -> recommendations.wear(owner, saved.id().toString(), List.of(), null));
        assertTrue(refused.getMessage().contains("种草"), refused.getMessage());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM wear_log WHERE owner_username=?", Integer.class, owner));
        recommendations.wear(owner, null, List.of(owned.id().toString()), null);
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM wear_log WHERE owner_username=?", Integer.class, owner));
        // Trashed garments still cannot go into an outfit.
        var trashed = garment(owner, "TRASHED", "旧衬衫", "衬衫", "蓝色");
        var withTrashed = List.of(new OutfitRepository.ItemWrite(trashed.id(), trashed.asset(), "OTHER", 300, 400, 300, 400, 0, 0, "测试衣物",
            0, 0, 1, 1, UUID.randomUUID(), "GARMENT", null, null, false, false));
        assertThrows(ProcessingException.class, () -> outfits.create(new OutfitRepository.SaveRequest(null, "回收站", new OutfitRepository.SceneWrite(2, withTrashed)), owner));
    }

    @Test void confirmKeepsWantedAndOwnershipSwitchesBothWays() {
        String owner = account();
        var draft = garment(owner, "DRAFT", "直播间看中的风衣", "风衣", "卡其色");
        var wanted = garments.confirm(draft.id(), new GarmentRepository.Confirm(0L, draft.asset(), Map.of(), List.of(), false, true));
        assertEquals("WANTED", wanted.status());
        // Re-confirming without saying keeps it 种草 (old clients never send wanted).
        assertEquals("WANTED", garments.confirm(draft.id(), new GarmentRepository.Confirm(wanted.revision(), draft.asset(), Map.of(), List.of())).status());
        var current = garments.get(draft.id());
        var owned = garments.setOwned(draft.id(), current.revision(), true);
        assertEquals("ACTIVE", owned.status());
        assertEquals("直播间看中的风衣", owned.name(), "the record is kept when bought");
        assertEquals("WANTED", garments.setOwned(draft.id(), owned.revision(), false).status());
        var stale = assertThrows(ProcessingException.class, () -> garments.setOwned(draft.id(), owned.revision(), true));
        assertEquals("GARMENT_VERSION_CONFLICT", stale.code());
        // Trash and restore come back as 种草.
        var trashed = garments.trash(draft.id(), garments.get(draft.id()).revision());
        assertThrows(ProcessingException.class, () -> garments.setOwned(draft.id(), trashed.revision(), true));
        assertEquals("WANTED", garments.restore(draft.id(), trashed.revision()).status());
        // A draft cannot be switched before it is confirmed; a plain confirm still puts it in the closet as owned.
        var other = garment(owner, "DRAFT", "衬衫", "衬衫", "白色");
        assertThrows(ProcessingException.class, () -> garments.setOwned(other.id(), 0L, false));
        assertEquals("ACTIVE", garments.confirm(other.id(), new GarmentRepository.Confirm(0L, other.asset(), Map.of(), List.of())).status());
    }

    @Test void closetListsByOwnershipAndCountsOnlyOwned() {
        String owner = account();
        garment(owner, "ACTIVE", "白T", "T恤", "白色");
        garment(owner, "WANTED", "种草的红裙", "连衣裙", "红色");
        assertEquals(Set.of("白T"), ids(garments.listCloset(owner, "ACTIVE", "", "", "", "", 1, 20)));
        assertEquals(Set.of("种草的红裙"), ids(garments.listCloset(owner, "WANTED", "", "", "", "", 1, 20)));
        assertEquals(Set.of("白T", "种草的红裙"), ids(garments.listCloset(owner, "ACTIVE,WANTED", "", "", "", "", 1, 20)));
        var summary = summaries.summary(owner, "", "");
        assertEquals(1, summary.get("totalActive"));
        assertEquals(1L, summary.get("wantedCount"));
        assertEquals(1, summary.get("count"), "种草 is not counted as an owned garment");
        assertTrue(GarmentRepository.LIST_STATUSES.contains("WANTED"));
    }

    @Test void searchFollowsOwnershipAndDefaultsToOwned() {
        String owner = account();
        garment(owner, "ACTIVE", "白T", "T恤", "白色");
        garment(owner, "WANTED", "种草的红裙", "连衣裙", "红色");
        assertTrue(search.search(owner, "红色").hits().isEmpty(), "the assistant and old callers only see owned garments");
        assertEquals(1, search.searchIn(owner, "红色", Ownership.ALL).hits().size());
        assertEquals(1, search.searchIn(owner, "红色", Ownership.WANTED).hits().size());
        assertTrue(search.searchIn(owner, "白色", Ownership.WANTED).hits().isEmpty());
        assertEquals(2, search.searchIn(owner, "春", Ownership.ALL).hits().size());
        assertThrows(ProcessingException.class, () -> Ownership.of("BOUGHT"));
        assertEquals(Ownership.OWNED, Ownership.of(null));
    }

    @Test void recommendationsNeverUseWantedGarments() {
        String owner = account();
        garment(owner, "ACTIVE", "白T", "T恤", "白色"); garment(owner, "ACTIVE", "黑T", "T恤", "黑色");
        garment(owner, "ACTIVE", "牛仔裤", "牛仔裤", "蓝色"); garment(owner, "ACTIVE", "卡其裤", "长裤", "卡其色"); garment(owner, "ACTIVE", "小白鞋", "运动鞋", "白色");
        var wanted = new HashSet<String>();
        for (var name : List.of("种草衬衫", "种草半裙", "种草乐福鞋", "种草西裤"))
            wanted.add(garment(owner, "WANTED", name, name.contains("鞋") ? "乐福鞋" : name.contains("半裙") ? "半身裙" : name.contains("西裤") ? "西裤" : "衬衫", "浅蓝色").id().toString());
        var view = recommendations.recommend(owner, Intent.of(Intent.Occasion.DAILY).withTemperature(20.0).withSources(Map.of("temperatureC", "USER"))
            .normalized(java.time.Clock.fixed(java.time.Instant.parse("2026-10-08T02:00:00Z"), java.time.ZoneOffset.UTC)), "TEST");
        assertFalse(view.outfits().isEmpty());
        for (var outfit : view.outfits()) for (var g : outfit.garments()) assertFalse(wanted.contains(g.id()), "种草 garment recommended: " + g.name());
    }

    @Test void duplicateMatchesSayWhetherTheOtherIsOwnedOrWanted() {
        String owner = account();
        var wanted = garment(owner, "WANTED", "种草的红裙", "连衣裙", "红色");
        var draft = garment(owner, "DRAFT", "又截了一张红裙", "连衣裙", "红色");
        // Without image fingerprints in this test there may be no match at all; when there is one it must carry the status.
        similar.flags(owner, List.of(draft.id().toString())).values().forEach(item -> assertEquals("WANTED", item.status()));
        var list = similar.similar(owner, draft.id().toString(), 10);
        @SuppressWarnings("unchecked") var items = (List<SimilarGarments.Item>) list.get("items");
        items.forEach(item -> { assertEquals(wanted.id().toString(), item.id()); assertEquals("WANTED", item.status()); });
    }

    @Test void wantedLabelIsCustomizableAndResettable() {
        String owner = account();
        assertEquals("种草", preferences.get(owner).wantedLabel());
        assertFalse(preferences.get(owner).customized());
        assertEquals("想要", preferences.update(owner, Map.of("wantedLabel", " 想要 ")).wantedLabel());
        assertTrue(preferences.get(owner).customized());
        assertThrows(ProcessingException.class, () -> preferences.update(owner, Map.of("wantedLabel", "这个名字实在太长了")));
        assertThrows(ProcessingException.class, () -> preferences.update(owner, Map.of("wantedLabel", "<b>")));
        assertThrows(ProcessingException.class, () -> preferences.update(owner, Map.of("wantedLabel", 3)));
        assertEquals("想要", preferences.update(owner, Map.of()).wantedLabel(), "a patch without the key changes nothing");
        var reset = new HashMap<String, Object>(); reset.put("wantedLabel", null);
        assertEquals("种草", preferences.update(owner, reset).wantedLabel());
        assertEquals("种草", preferences.update(owner, Map.of("wantedLabel", "")).wantedLabel());
    }

    /** 账号偏好（2026-12-02 设计）：打开页、上次离开的页面与衣柜展示方式跟随账号，非法值拒收，默认值存 NULL。 */
    @Test void startPageAndWardrobeLayoutFollowTheAccount() {
        String owner = account();
        var fresh = preferences.get(owner);
        assertEquals("today", fresh.startPage());
        assertEquals("grid", fresh.wardrobeLayout());
        assertNull(fresh.lastPage());
        assertEquals("想要", preferences.update(owner, Map.of("wantedLabel", "想要")).wantedLabel());
        var chosen = preferences.update(owner, Map.of("startPage", "wardrobe", "wardrobeLayout", "rack"));
        assertEquals("wardrobe", chosen.startPage());
        assertEquals("rack", chosen.wardrobeLayout());
        assertEquals("想要", chosen.wantedLabel(), "other preferences stay untouched");
        assertNull(preferences.update(owner, Map.of("lastPage", "/outfits")).lastPage(), "the last page is only kept while the start page is last");
        assertEquals("/garment/abc-123", preferences.update(owner, Map.of("startPage", "last", "lastPage", "/garment/abc-123")).lastPage());
        assertEquals("/try/album", preferences.update(owner, Map.of("lastPage", "/try/album")).lastPage());
        assertEquals("/fitting", preferences.update(owner, Map.of("lastPage", "/fitting")).lastPage());
        for (Object bad : List.of("/try-on", "/admin", "/login", "/wardrobe?q=1", "https://example.com/today", "/garment/../x", 3))
            assertThrows(ProcessingException.class, () -> preferences.update(owner, Map.of("lastPage", bad)), String.valueOf(bad));
        assertThrows(ProcessingException.class, () -> preferences.update(owner, Map.of("startPage", "admin")));
        assertThrows(ProcessingException.class, () -> preferences.update(owner, Map.of("wardrobeLayout", "list")));
        assertNull(preferences.update(owner, Map.of("startPage", "today")).lastPage(), "leaving last forgets the page");
        assertNull(db.queryForObject("SELECT start_page FROM closet_preference WHERE owner_username=?", String.class, owner), "the default is stored as NULL");
        var reset = new HashMap<String, Object>(); reset.put("wardrobeLayout", null);
        assertEquals("grid", preferences.update(owner, reset).wardrobeLayout());
    }

    /** 衣柜排序与筛选跟随账号（V96）：整体替换、规范化，未知键丢弃，非法值拒收，null 即忘掉。 */
    @Test void wardrobeSortAndFiltersFollowTheAccount() {
        String owner = account();
        assertNull(preferences.get(owner).wardrobeView(), "never set");
        var raw = new HashMap<String, Object>();
        raw.put("sort", "color"); raw.put("ownership", "WANTED");
        raw.put("category", List.of(" 裙子 ", "裤子", "裙子", "")); raw.put("season", List.of("夏"));
        raw.put("imageStyle", ""); raw.put("tag", "通勤"); raw.put("q", "红色连衣裙"); raw.put("page", 3);
        var saved = preferences.update(owner, Map.of("wardrobeView", raw)).wardrobeView();
        assertEquals(Map.of("sort", "color", "ownership", "WANTED", "category", List.of("裙子", "裤子"), "season", List.of("夏"), "tag", "通勤"), saved,
                "trimmed, deduplicated, empty values and unknown keys (search text, page) dropped");
        assertEquals(saved, preferences.update(owner, Map.of("startPage", "wardrobe")).wardrobeView(), "other keys leave it alone");
        assertEquals(Map.of("sort", "name"), preferences.update(owner, Map.of("wardrobeView", Map.of("sort", "name"))).wardrobeView(), "replaced as a whole");
        for (Object bad : List.of(Map.of("sort", "price"), Map.of("ownership", "MINE"), Map.of("imageStyle", "OIL"), Map.of("category", "裙子"),
                Map.of("color", List.of("<b>")), Map.of("season", List.of(1)), Map.of("category", java.util.Collections.nCopies(11, "裙子")), "sort=name"))
            assertThrows(ProcessingException.class, () -> preferences.update(owner, Map.of("wardrobeView", bad)), String.valueOf(bad));
        var forget = new HashMap<String, Object>(); forget.put("wardrobeView", null);
        assertNull(preferences.update(owner, forget).wardrobeView());
        db.update("UPDATE closet_preference SET wardrobe_view='{broken' WHERE owner_username=?", owner);
        assertNull(preferences.get(owner).wardrobeView(), "a stored value that no longer parses counts as never set");
    }
}
