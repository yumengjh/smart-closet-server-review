package com.smartcloset.security;

import static org.junit.jupiter.api.Assertions.*;

import com.smartcloset.image.ProcessingException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;

/** Per-user ceilings of issue #128 against the real migrated schema (V45), without a Spring context. */
class ResourceLimitsTest {
    com.zaxxer.hikari.HikariDataSource data;
    JdbcTemplate db;
    DataSourceTransactionManager manager;
    final AtomicLong now = new AtomicLong(1_000_000_000L);

    @BeforeEach void setup() {
        data = new com.zaxxer.hikari.HikariDataSource();
        data.setJdbcUrl("jdbc:h2:mem:limits-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1"); data.setUsername("sa"); data.setPassword("");
        data.setMaximumPoolSize(4);
        Flyway.configure().dataSource(data).locations("classpath:db/migration/h2").load().migrate();
        db = new JdbcTemplate(data); manager = new DataSourceTransactionManager(data);
        for (String name : List.of("alice", "bob"))
            db.update("INSERT INTO closet_user(username,password_hash,role,must_change_password,enabled,created_at_ms) VALUES(?,'x','USER',0,1,0)", name);
    }
    @AfterEach void cleanup() { db.execute("SHUTDOWN"); data.close(); }

    ResourceLimits limits(Integer garments, DataSize storage, Integer uploads, Integer agentRuns) {
        return new ResourceLimits(db, manager, new ResourceLimitProperties(garments, storage, uploads, null, null, agentRuns), now::get);
    }
    static ProcessingException refused(Runnable action) { return assertThrows(ProcessingException.class, action::run); }

    String job(String owner) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO workflow_job(id,fingerprint,status,created_at_ms,updated_at_ms,request_json,requires_review,version,owner_username) VALUES(?,?,'SUCCEEDED',0,0,'{}',0,0,?)", id, id, owner);
        return id;
    }
    String asset(String job, long bytes) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO image_asset(id,job_id,file_name,sha256,byte_size,width,height,kind,review_status,created_at_ms) VALUES(?,?,?,?,?,1,1,'INPUT','NOT_REQUIRED',0)",
                id, job, "f-" + id.substring(0, 8) + ".png", "s", bytes);
        return id;
    }
    void garment(String owner, String status) {
        String a = asset(job(owner), 10);
        db.update("INSERT INTO garment(id,source_asset_id,display_asset_id,source_origin,overrides_json,display_user_selected,revision,created_at_ms,updated_at_ms,owner_username,closet_status) VALUES(?,?,?,'USER_UPLOAD','{}',0,0,0,0,?,?)",
                UUID.randomUUID().toString(), a, a, owner, status);
    }

    @Test void garmentCeilingCountsDraftsAndClosetButNotTrashOrOtherAccounts() {
        var limits = limits(3, null, null, null);
        garment("alice", "ACTIVE"); garment("alice", "DRAFT"); garment("alice", "TRASHED"); garment("bob", "ACTIVE"); garment("bob", "ACTIVE");
        assertEquals(2, limits.garmentCount("alice"));
        limits.checkGarments("alice", 1);
        var tooMany = refused(() -> limits.checkGarments("alice", 2));
        assertEquals(HttpStatus.CONFLICT, tooMany.status()); assertEquals("GARMENT_LIMIT_REACHED", tooMany.code());
        assertTrue(tooMany.getMessage().contains("最多保存 3 件") && tooMany.getMessage().contains("再添加 2 件"), tooMany.getMessage());
        garment("alice", "ACTIVE");
        assertEquals("GARMENT_LIMIT_REACHED", refused(() -> limits.checkGarments("alice", 1)).code());
        limits(0, null, null, null).checkGarments("alice", 100);
    }

    @Test void storageCeilingSumsWorkflowImagesAndBatchOriginalsOfTheOwnerOnly() {
        var limits = limits(null, DataSize.ofKilobytes(100), null, null);
        String job = job("alice"); asset(job, 30 * 1024); asset(job, 20 * 1024);
        asset(job("bob"), 500 * 1024);
        db.update("INSERT INTO clothing_batch(id,owner_username,fingerprint,created_at_ms,state_json,source_bytes) VALUES(?,?,?,?,?,?)",
                UUID.randomUUID().toString(), "alice", "f", 0, "{}", 40 * 1024);
        assertEquals(90 * 1024, limits.storedBytes("alice"));
        limits.checkStorage("alice", 10 * 1024);
        var full = refused(() -> limits.checkStorage("alice", 10 * 1024 + 1));
        assertEquals(HttpStatus.CONFLICT, full.status()); assertEquals("STORAGE_LIMIT_REACHED", full.code());
        assertTrue(full.getMessage().contains("上限 100 KB"), full.getMessage());
        limits(null, DataSize.ofBytes(0), null, null).checkStorage("alice", Long.MAX_VALUE / 2);
    }

    @Test void uploadWindowSlidesPerAccountAndSurvivesANewInstance() {
        var limits = limits(null, null, 3, null);
        for (int i = 0; i < 3; i++) { limits.recordUpload("alice", 100); now.addAndGet(1000); }
        var busy = refused(() -> limits.recordUpload("alice", 100));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, busy.status()); assertEquals("UPLOAD_RATE_LIMITED", busy.code());
        assertEquals(57_000, busy.retryAfterMillis(), "the oldest upload leaves the window 57 seconds later");
        limits.recordUpload("bob", 100);
        // A restarted server reads the same rows.
        assertEquals("UPLOAD_RATE_LIMITED", refused(() -> limits(null, null, 3, null).recordUpload("alice", 100)).code());
        now.addAndGet(57_000);
        limits.recordUpload("alice", 100);
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM upload_event WHERE owner_username='alice'", Integer.class), "rows past the window are pruned");
        limits(null, null, -1, null).recordUpload("alice", 100);
    }

    @Test void agentRunsCountOtherFreshConversationsOnly() {
        var limits = limits(null, null, null, 2);
        long fresh = now.get();
        for (int i = 0; i < 4; i++)
            db.update("INSERT INTO agent_session(id,owner_username,title,created_at,updated_at) VALUES(?,?,?,0,0)", "s" + i, i < 3 ? "alice" : "bob", "t");
        db.update("UPDATE agent_session SET active_run='r',active_at=? WHERE id IN ('s0','s3')", fresh);
        db.update("UPDATE agent_session SET active_run='r',active_at=? WHERE id='s1'", fresh - 200_000);
        limits.checkAgentRuns("alice", "s2", fresh - 130_000);
        db.update("UPDATE agent_session SET active_at=? WHERE id='s1'", fresh);
        var busy = refused(() -> limits.checkAgentRuns("alice", "s2", fresh - 130_000));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, busy.status()); assertEquals("AGENT_CONCURRENCY_LIMIT", busy.code());
        limits.checkAgentRuns("alice", "s1", fresh - 130_000);
        limits(null, null, null, 0).checkAgentRuns("alice", "s2", fresh - 130_000);
    }

    @Test void bodyFilterRefusesOversizedOrdinaryAndLoginBodiesButLeavesUploadsAndManagementAlone() throws Exception {
        var filter = new RequestBodyLimitFilter(1024, 64);
        assertEquals(413, run(filter, "/api/garments/x", "application/json", new byte[1025], false).getStatus());
        assertEquals(200, run(filter, "/api/garments/x", "application/json", new byte[1024], false).getStatus());
        var login = run(filter, "/api/auth/login", "application/json", new byte[65], false);
        assertEquals(413, login.getStatus());
        assertTrue(login.getContentAsString().contains("REQUEST_TOO_LARGE") && login.getContentAsString().contains("请求内容过大"), login.getContentAsString());
        assertEquals(200, run(filter, "/api/auth/login", "application/json", new byte[64], false).getStatus());
        assertEquals(413, run(filter, "/api/garments/x", "application/json", new byte[2000], true).getStatus(), "chunked bodies are read up to the ceiling");
        assertEquals(200, run(filter, "/api/garments/x", "application/json", new byte[800], true).getStatus());
        assertEquals(200, run(filter, "/api/closet/quick-intakes", "multipart/form-data; boundary=x", new byte[5000], false).getStatus());
        assertEquals(200, run(filter, "/api/manage/v1/users", "application/json", new byte[5000], false).getStatus());
    }
    MockHttpServletResponse run(RequestBodyLimitFilter filter, String path, String type, byte[] body, boolean chunked) throws Exception {
        var request = chunked ? new MockHttpServletRequest("POST", path) {
            @Override public int getContentLength() { return -1; }
            @Override public long getContentLengthLong() { return -1; }
        } : new MockHttpServletRequest("POST", path);
        request.setContentType(type); request.setContent(body);
        if (chunked) request.addHeader("Transfer-Encoding", "chunked");
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain() {
            @Override public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse res) throws java.io.IOException {
                assertEquals(body.length, req.getInputStream().readAllBytes().length, "the controller still sees the whole body");
            }
        };
        filter.doFilter(request, response, chain);
        return response;
    }

    @Test void uploadPathsAreSortedByWhatTheyKeep() {
        assertTrue(UploadLimitInterceptor.matches(UploadLimitInterceptor.NEW_GARMENTS, "/api/closet/garments"));
        assertTrue(UploadLimitInterceptor.matches(UploadLimitInterceptor.NEW_GARMENTS, "/api/closet/batches/abc/sources"));
        assertFalse(UploadLimitInterceptor.matches(UploadLimitInterceptor.NEW_GARMENTS, "/api/closet/garments/abc/photo"));
        assertTrue(UploadLimitInterceptor.matches(UploadLimitInterceptor.QUERY_ONLY, "/api/garments/search-by-image/"));
        assertFalse(UploadLimitInterceptor.matches(UploadLimitInterceptor.QUERY_ONLY, "/api/me/person-baselines/upload-and-generate"));
    }
}
