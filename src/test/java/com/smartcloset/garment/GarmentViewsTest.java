package com.smartcloset.garment;

import static org.junit.jupiter.api.Assertions.*;

import com.smartcloset.security.ClosetAccountService;
import com.smartcloset.workflow.Workflow.*;
import com.smartcloset.workflow.persistence.WorkflowRepository;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;

/**
 * Issue #198: the batched closet page views and task rows are exactly what the one-by-one loads give, and their number
 * of queries does not grow with the page.
 */
@SpringBootTest(properties = {"spring.config.import=optional:file:./target/no-local-secrets.yml", "closet.model-path=target/absent-style-model.onnx", "closet.embedding-model-path=target/absent-embedding.onnx"})
class GarmentViewsTest {
    @TempDir static Path storage;
    @DynamicPropertySource static void configure(DynamicPropertyRegistry registry) { registry.add("closet.storage-dir", () -> storage.toString()); }
    @Autowired JdbcTemplate db;
    @Autowired DataSource dataSource;
    @Autowired ObjectMapper json;
    @Autowired GarmentRepository garments;
    @Autowired WorkflowRepository workflows;
    @Autowired ClosetAccountService accounts;
    String owner;
    long clock = 1_000;

    @BeforeEach void account() {
        owner = "views-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.create(owner, "garment-views-password", "USER");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(owner, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }
    @AfterEach void logout() { SecurityContextHolder.clearContext(); }

    private String job(String garment) {
        String id = UUID.randomUUID().toString(); long now = clock++;
        db.update("INSERT INTO workflow_job(id,fingerprint,status,created_at_ms,updated_at_ms,request_json,requires_review,version,owner_username,garment_id,input_url,output_url) VALUES(?,?,'SUCCEEDED',?,?,?,0,0,?,?,?,?)",
            id, id, now, now, garment == null ? "{}" : "{\"garmentId\":\"" + garment + "\"}", owner, garment, "/api/workflows/" + id + "/files/input.png", "/api/workflows/" + id + "/files/step-1.png");
        return id;
    }
    private String asset(String job, String file, String kind) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO image_asset(id,job_id,file_name,sha256,byte_size,width,height,kind,review_status,created_at_ms) VALUES(?,?,?,'x',1,40,60,?,'APPROVED',?)", id, job, file, kind, clock++);
        return id;
    }
    private void step(String job, int no, Type type, Status status, String output) {
        var result = new StepResult(no, type, status, Instant.ofEpochMilli(clock), Instant.ofEpochMilli(clock++), null, output == null ? null : "/api/workflows/" + job + "/files/" + output, null, null, null);
        db.update("INSERT INTO workflow_step(id,job_id,step_no,step_type,status,result_json) VALUES(?,?,?,?,?,?)", job + ":" + no, job, no, type.name(), status.name(), json.writeValueAsString(result));
    }
    /** A garment whose first job holds its source picture. */
    private String garment(String status, String name, boolean favorite, String overrides) {
        String id = UUID.randomUUID().toString(), first = job(null), source = asset(first, "input.png", "INPUT");
        long now = clock++;
        db.update("INSERT INTO garment(id,source_asset_id,display_asset_id,source_origin,overrides_json,automatic_json,display_user_selected,revision,created_at_ms,updated_at_ms,owner_username,closet_status,name,favorite) VALUES(?,?,?,'USER_UPLOAD',?,?,0,3,?,?,?,?,?,?)",
            id, source, source, overrides, "{\"assessment\":\"READY\",\"attributes\":{\"category\":{\"values\":[\"衬衫\"],\"status\":\"OBSERVED\",\"evidence\":\"领口\"},\"primaryColor\":{\"values\":[\"白色\"],\"status\":\"OBSERVED\",\"evidence\":\"\"}},\"issues\":[]}",
            now, now, owner, status, name, favorite);
        db.update("UPDATE workflow_job SET garment_id=?,request_json=? WHERE id=?", id, "{\"garmentId\":\"" + id + "\"}", first);
        return id;
    }
    private void latest(String garment, String job) { db.update("UPDATE garment SET latest_image_job_id=? WHERE id=?", job, garment); }

    private List<UUID> wardrobe() {
        // Plain: no image job.
        var plain = garment("ACTIVE", "白衬衫", false, "{}");
        // Generated and stickered: AI flags on the images, its own sticker asset, two runs.
        var stickered = garment("ACTIVE", null, true, "{\"category\":[\"T恤\"]}");
        job(stickered);
        var j2 = job(stickered); asset(j2, "step-1.png", "GENERATE"); asset(j2, "step-2.png", "BASE"); asset(j2, "step-3.png", "STICKER");
        step(j2, 0, Type.RECOGNIZE, Status.SUCCEEDED, null); step(j2, 1, Type.GENERATE, Status.SUCCEEDED, "step-1.png");
        step(j2, 2, Type.ENSURE_TRANSPARENCY, Status.SUCCEEDED, "step-2.png"); step(j2, 3, Type.STICKER, Status.SUCCEEDED, "step-3.png");
        latest(stickered, j2);
        // Sticker step succeeded without its own asset: the newest BASE_STICKER of the garment is used.
        var fallback = garment("DRAFT", "草稿", false, "{}");
        var older = job(fallback); asset(older, "step-0.png", "BASE_STICKER"); asset(older, "step-1.png", "BASE_STICKER");
        var j3 = job(fallback); step(j3, 0, Type.STICKER, Status.SUCCEEDED, "step-0.png"); latest(fallback, j3);
        // Latest image job without a sticker step.
        var noSticker = garment("ACTIVE", "外套", false, "{}");
        var j4 = job(noSticker); step(j4, 0, Type.RECOGNIZE, Status.SUCCEEDED, null); latest(noSticker, j4);
        // Sticker still pending and nothing to fall back on.
        var pending = garment("ACTIVE", "裙子", false, "{}");
        var j5 = job(pending); step(j5, 0, Type.STICKER, Status.PENDING, null); latest(pending, j5);
        return List.of(UUID.fromString(pending), UUID.fromString(plain), UUID.fromString(fallback), UUID.fromString(stickered), UUID.fromString(noSticker));
    }

    @Test void batchedViewsEqualOneByOneLoadsInTheGivenOrder() {
        var ids = wardrobe();
        var expected = ids.stream().map(garments::get).toList();
        assertEquals(expected, garments.views(ids));
        assertTrue(expected.get(3).imageProcessing().stickerReady(), "the generated garment has its sticker");
        assertTrue(expected.get(3).images().stream().anyMatch(GarmentRepository.ImageOption::aiGenerated));
        assertTrue(expected.get(2).imageProcessing().stickerReady(), "the draft falls back to its BASE_STICKER");
        assertFalse(expected.get(0).imageProcessing().stickerReady());
        var missing = new ArrayList<>(ids); missing.add(1, UUID.randomUUID());
        assertEquals(expected, garments.views(missing), "unknown ids are left out");
        assertEquals(List.of(), garments.views(List.of()));
    }

    @Test void closetPageUsesAFixedNumberOfQueries() {
        var ids = wardrobe();
        var queries = new AtomicInteger();
        var source = counting(dataSource, queries);
        var counted = new GarmentRepository(new JdbcTemplate(source), json, new org.springframework.jdbc.datasource.DataSourceTransactionManager(source), null);
        counted.views(ids.subList(0, 1));
        int one = queries.getAndSet(0);
        counted.views(ids);
        int five = queries.getAndSet(0);
        ids.forEach(counted::get);
        int oneByOne = queries.get();
        assertTrue(five <= 9 && five <= one + 2, "views of 5 took " + five + " queries, of 1 took " + one);
        assertTrue(oneByOne > 3 * five, "one by one took " + oneByOne);
    }

    @Test void recentTasksMatchFullJobLoads() {
        wardrobe();
        job(null);
        var rows = workflows.recentTasks(1, 50);
        var history = workflows.history(1, 50, null).items();
        assertEquals(history.stream().map(Summary::id).toList(), rows.stream().map(WorkflowRepository.TaskRow::id).toList());
        for (var row : rows) {
            var job = workflows.get(row.id());
            assertEquals(job.status(), row.status()); assertEquals(job.createdAt(), row.createdAt()); assertEquals(job.request(), row.request());
            assertEquals(job.inputUrl(), row.inputUrl()); assertEquals(job.outputUrl(), row.outputUrl()); assertEquals(job.steps(), row.steps()); assertEquals(job.error(), row.error());
        }
        var titled = rows.stream().map(r -> r.request().garmentId()).filter(Objects::nonNull).toList();
        var fields = garments.effectiveFields(titled);
        titled.forEach(id -> assertEquals(garments.get(id).effective(), fields.get(id)));
        assertEquals(rows.subList(2, 4).stream().map(WorkflowRepository.TaskRow::id).toList(),
            workflows.recentTasks(2, 2).stream().map(WorkflowRepository.TaskRow::id).toList(), "pages are honoured");
    }

    @Test void memoizedFieldsFollowTheStoredJsonEvenWithoutANewRevision() {
        var id = garment("ACTIVE", "白衬衫", false, "{}");
        java.util.function.Supplier<List<String>> category = () -> garments.projection(owner).stream()
            .filter(g -> g.id().toString().equals(id)).findFirst().orElseThrow().fields().get("category");
        assertEquals(List.of("衬衫"), category.get());
        assertEquals(List.of("衬衫"), category.get(), "a second read comes from the memo and is the same");
        // A backfill may rewrite recognition without touching revision or updated_at.
        db.update("UPDATE garment SET automatic_json=REPLACE(automatic_json,'衬衫','卫衣') WHERE id=?", id);
        assertEquals(List.of("卫衣"), category.get());
        db.update("UPDATE garment SET overrides_json=? WHERE id=?", "{\"category\":[\"T恤\"]}", id);
        assertEquals(List.of("T恤"), category.get());
        assertTrue(garments.metadataOptions(owner).get("category").contains("T恤"));
        assertFalse(garments.metadataOptions(owner).get("category").contains("衬衫"));
        var fields = garments.projection(owner).getFirst().fields();
        fields.put("category", List.of("改了"));
        assertEquals(List.of("T恤"), category.get(), "one caller changing its map leaves the next read alone");
    }

    @Test void thePoolReportsBorrowsToTheSlowRequestLog() {
        assertNotNull(((com.zaxxer.hikari.HikariDataSource) dataSource).getMetricsTrackerFactory(), "issue #198: request timing tracks the pool");
    }

    /** Counts the statements the repository prepares. */
    private static DataSource counting(DataSource target, AtomicInteger count) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (p, m, a) -> {
            // Its own identity, so Spring never mistakes it for the real pool and hands out an uncounted connection.
            if (m.getName().equals("equals")) return p == a[0];
            if (m.getName().equals("hashCode")) return System.identityHashCode(p);
            Object result = m.invoke(target, a);
            if (!(result instanceof Connection connection)) return result;
            return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (cp, cm, ca) -> {
                if (cm.getName().startsWith("prepare")) count.incrementAndGet();
                try { return cm.invoke(connection, ca); }
                catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
            });
        });
    }
}
