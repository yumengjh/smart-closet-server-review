package com.smartcloset.feedback;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.security.AuditKey;
import com.smartcloset.security.ClosetAccountService;
import jakarta.servlet.Filter;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * docs/design/2026-11-23-用户反馈：匿名提交与后台处理设计.md: signed-in feedback carries the account by default and can leave it out;
 * signed-out feedback needs the CSRF token and a solved, fresh, unused challenge, and is limited per address and site-wide;
 * nothing stores the address; replies reach ACCOUNT feedback only, through an in-site notification.
 */
@SpringBootTest(properties = {"spring.config.import=optional:file:./target/no-local-secrets.yml", "closet.model-path=target/absent.onnx",
        "closet.management.enabled=false", "closet.feedback.challenge-difficulty=8", "closet.feedback.challenge-min-wait=0s",
        "closet.feedback.anonymous-global-hourly=5", "closet.feedback.account-daily=4"})
class FeedbackApiTest {
    @TempDir static Path storage;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) { p.add("closet.storage-dir", storage::toString); }

    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter security;
    @Autowired ObjectMapper json;
    @Autowired ClosetAccountService accounts;
    @Autowired FeedbackService feedback;
    @Autowired FeedbackProperties properties;
    @Autowired AuditKey keys;
    @Autowired JdbcTemplate db;
    MockMvc mvc;

    @BeforeEach void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(security).build();
        db.update("DELETE FROM feedback_attempt");
        db.update("DELETE FROM feedback");
        var current = feedback.settings();
        if (!current.anonymousEnabled()) feedback.updateSettings(new FeedbackService.SettingsChange(true, current.revision()));
    }

    @Test void signedInFeedbackCarriesTheAccountByDefaultAndCanLeaveItOut() throws Exception {
        String name = account();
        var session = session(name);
        mvc.perform(get("/api/feedback/options").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.signedIn").value(true)).andExpect(jsonPath("$.maxLength").value(1000));

        var created = body(submit(session, null, Map.of("category", "PROBLEM", "content", "  上传照片一直转圈  ", "page", "/add", "platform", "MOBILE",
                "webVersion", "1.2.3", "contact", "should be ignored", "username", "someone-else")).andExpect(status().isCreated()));
        assertEquals("ACCOUNT", created.path("submitter").asString());
        String id = created.path("id").asString();
        var row = db.queryForMap("SELECT username,content,contact,page,platform,web_version,status FROM feedback WHERE id=?", id);
        assertEquals(name, row.get("USERNAME"), "The session decides who sent it, never the body");
        assertEquals("上传照片一直转圈", row.get("CONTENT"));
        assertNull(row.get("CONTACT"), "Feedback with the account takes no contact");
        assertEquals("/add", row.get("PAGE")); assertEquals("MOBILE", row.get("PLATFORM")); assertEquals("1.2.3", row.get("WEB_VERSION"));

        var again = body(submit(session, null, Map.of("category", "PROBLEM", "content", "上传照片一直转圈")).andExpect(status().isOk()));
        assertTrue(again.path("duplicate").asBoolean());
        assertEquals(id, again.path("id").asString(), "A repeat within ten minutes answers the stored item");

        var hidden = body(submit(session, null, Map.of("category", "IDEA", "content", "希望能按季节筛选", "attachAccount", false, "contact", "微信 abc",
                "page", "/garment/0f9c2d", "platform", "TOASTER")).andExpect(status().isCreated()));
        assertEquals("HIDDEN", hidden.path("submitter").asString());
        assertTrue(hidden.path("id").isNull(), "Feedback without the account cannot be looked up again");
        var hiddenRow = db.queryForMap("SELECT username,contact,page,platform FROM feedback WHERE submitter='HIDDEN'");
        assertNull(hiddenRow.get("USERNAME"));
        assertEquals("微信 abc", hiddenRow.get("CONTACT"));
        assertEquals("/garment/0f9c2d", hiddenRow.get("PAGE"));
        assertNull(hiddenRow.get("PLATFORM"), "Unknown platforms are dropped");

        var mine = body(mvc.perform(get("/api/feedback/mine").session(session)).andExpect(status().isOk()));
        assertEquals(1, mine.path("total").asInt(), "My feedback lists ACCOUNT items only");
        assertEquals(id, mine.path("items").path(0).path("id").asString());
        assertEquals("NEW", mine.path("items").path(0).path("status").asString());
        mvc.perform(get("/api/feedback/mine")).andExpect(status().isUnauthorized());
    }

    @Test void contentRulesAndTheAccountLimit() throws Exception {
        var session = session(account());
        expectCode(submit(session, null, Map.of("content", "没有分类的反馈")), 400, "FEEDBACK_INVALID");
        expectCode(submit(session, null, Map.of("category", "PROBLEM", "content", "  太短 ")), 400, "FEEDBACK_INVALID");
        expectCode(submit(session, null, Map.of("category", "PROBLEM", "content", "字".repeat(1001))), 400, "FEEDBACK_INVALID");
        submit(session, null, Map.of("category", "OTHER", "content", "两个链接 https://a.example 和 https://b.example 都可以")).andExpect(status().isCreated());
        expectCode(submit(session, null, Map.of("category", "OTHER", "content", "不附账号时 https://a.example 和 www.b.example", "attachAccount", false)),
                400, "FEEDBACK_LINKS");
        expectCode(submit(session, null, Map.of("category", "OTHER", "content", "联系方式不能换行", "attachAccount", false, "contact", "a\nb")),
                400, "FEEDBACK_INVALID");
        for (int i = 1; i < properties.accountDaily(); i++)
            submit(session, null, Map.of("category", "IDEA", "content", "第 " + i + " 条建议内容", "attachAccount", i % 2 == 0)).andExpect(status().isCreated());
        var limited = submit(session, null, Map.of("category", "IDEA", "content", "超过每日上限的一条", "attachAccount", false));
        expectCode(limited, 429, "FEEDBACK_RATE_LIMITED");
        assertNotNull(limited.andReturn().getResponse().getHeader("Retry-After"));
    }

    @Test void signedOutFeedbackNeedsCsrfAndASolvedFreshChallenge() throws Exception {
        mvc.perform(get("/api/feedback/options")).andExpect(jsonPath("$.signedIn").value(false)).andExpect(jsonPath("$.anonymousEnabled").value(true));
        mvc.perform(post("/api/feedback").contentType("application/json").content("{\"category\":\"PROBLEM\",\"content\":\"登录页打不开了\"}"))
                .andExpect(status().isForbidden());
        expectCode(submit(null, "10.1.0.1", Map.of("category", "PROBLEM", "content", "登录页打不开了")), 400, "FEEDBACK_CHALLENGE_INVALID");

        String token = challenge();
        expectCode(submit(null, "10.1.0.1", Map.of("category", "PROBLEM", "content", "登录页打不开了", "challenge", token, "nonce", wrongNonce(token))),
                400, "FEEDBACK_CHALLENGE_INVALID");
        String nonce = solve(token, properties.challengeDifficulty());
        String tampered = token.substring(0, token.lastIndexOf('.') + 1) + "0".repeat(32);
        expectCode(submit(null, "10.1.0.1", Map.of("category", "PROBLEM", "content", "登录页打不开了", "challenge", tampered, "nonce", nonce)),
                400, "FEEDBACK_CHALLENGE_INVALID");

        var created = body(submit(null, "10.1.0.1", Map.of("category", "PROBLEM", "content", "登录页打不开了", "challenge", token, "nonce", nonce,
                "contact", "qq 12345", "page", "/login", "attachAccount", true)).andExpect(status().isCreated()));
        assertEquals("ANONYMOUS", created.path("submitter").asString());
        assertTrue(created.path("id").isNull());
        expectCode(submit(null, "10.1.0.1", Map.of("category", "PROBLEM", "content", "换一段内容再试一次", "challenge", token, "nonce", nonce)),
                400, "FEEDBACK_CHALLENGE_INVALID");

        var row = db.queryForMap("SELECT * FROM feedback WHERE submitter='ANONYMOUS'");
        assertNull(row.get("USERNAME"));
        assertEquals("qq 12345", row.get("CONTACT"));
        assertEquals("/login", row.get("PAGE"));
        assertTrue(row.values().stream().noneMatch(v -> v != null && v.toString().contains("10.1.0.1")), "The address is never stored");
        assertTrue(db.queryForList("SELECT bucket_key FROM feedback_attempt", String.class).stream().noneMatch(k -> k.contains("10.1.0.1")));
        assertTrue(db.queryForList("SELECT token_key FROM feedback_challenge_used", String.class).stream().noneMatch(k -> k.contains(token)));

        String linkToken = challenge();
        expectCode(submit(null, "10.1.0.2", Map.of("category", "OTHER", "content", "广告 https://a.example https://b.example", "challenge", linkToken,
                "nonce", solve(linkToken, properties.challengeDifficulty()))), 400, "FEEDBACK_LINKS");
    }

    @Test void signedOutLimitsPerAddressAndSiteWide() throws Exception {
        for (int i = 0; i < properties.anonymousAddressHourly(); i++) anonymous("10.2.0.1", "同一个地址第 " + i + " 条").andExpect(status().isCreated());
        var limited = anonymous("10.2.0.1", "同一个地址超出上限");
        expectCode(limited, 429, "FEEDBACK_RATE_LIMITED");
        assertNotNull(limited.andReturn().getResponse().getHeader("Retry-After"));
        anonymous("10.2.0.2", "换个地址就能发").andExpect(status().isCreated());
        anonymous("10.2.0.3", "全站匿名第五条").andExpect(status().isCreated());
        expectCode(anonymous("10.2.0.4", "全站匿名超出每小时总量"), 429, "FEEDBACK_RATE_LIMITED");
        submit(session(account()), null, Map.of("category", "PROBLEM", "content", "已登录不受匿名总量影响")).andExpect(status().isCreated());
    }

    @Test void theRuntimeSwitchClosesSignedOutFeedbackOnly() throws Exception {
        String token = challenge();
        var current = feedback.settings();
        feedback.updateSettings(new FeedbackService.SettingsChange(false, current.revision()));
        assertThrows(ProcessingException.class, () -> feedback.updateSettings(new FeedbackService.SettingsChange(true, current.revision())),
                "A stale revision is refused");
        mvc.perform(get("/api/feedback/options")).andExpect(jsonPath("$.anonymousEnabled").value(false));
        expectCode(mvc.perform(get("/api/feedback/challenge")), 403, "FEEDBACK_ANONYMOUS_CLOSED");
        expectCode(submit(null, "10.3.0.1", Map.of("category", "PROBLEM", "content", "关掉以后还能发吗", "challenge", token,
                "nonce", solve(token, properties.challengeDifficulty()))), 403, "FEEDBACK_ANONYMOUS_CLOSED");
        submit(session(account()), null, Map.of("category", "PROBLEM", "content", "登录后照常可以反馈", "attachAccount", false)).andExpect(status().isCreated());
    }

    @Test void repliesReachAccountFeedbackThroughANotification() throws Exception {
        String name = account();
        var session = session(name);
        String id = body(submit(session, null, Map.of("category", "PROBLEM", "content", "试穿页面黑屏了"))).path("id").asString();
        submit(session, null, Map.of("category", "PROBLEM", "content", "不附账号的一条反馈", "attachAccount", false)).andExpect(status().isCreated());
        String hiddenId = db.queryForObject("SELECT id FROM feedback WHERE submitter='HIDDEN'", String.class);

        var replied = feedback.edit(id, new FeedbackService.Edit(1L, "PROCESSING", "  已经在修了，谢谢你  ", "内部：相机权限"));
        assertEquals("PROCESSING", replied.status());
        assertEquals("已经在修了，谢谢你", replied.reply());
        assertNotNull(replied.repliedAtMs());
        assertEquals(2, replied.revision());
        assertThrows(ProcessingException.class, () -> feedback.edit(id, new FeedbackService.Edit(1L, "RESOLVED", null, null)));
        var notes = db.queryForList("SELECT kind,href,title FROM user_notification WHERE owner_username=?", name);
        assertEquals(1, notes.size());
        assertEquals("FEEDBACK_REPLY", notes.getFirst().get("KIND"));
        assertEquals("/feedback", notes.getFirst().get("HREF"));
        feedback.edit(id, new FeedbackService.Edit(2L, "RESOLVED", null, null));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM user_notification WHERE owner_username=?", Integer.class, name),
                "A status change alone sends nothing");

        var mine = body(mvc.perform(get("/api/feedback/mine").session(session)));
        var item = mine.path("items").path(0);
        assertEquals("RESOLVED", item.path("status").asString());
        assertEquals("已经在修了，谢谢你", item.path("reply").asString());
        assertTrue(item.path("note").isMissingNode(), "The internal note never reaches the user");

        var refused = assertThrows(ProcessingException.class, () -> feedback.edit(hiddenId, new FeedbackService.Edit(1L, null, "回复不了", null)));
        assertEquals("FEEDBACK_REPLY_UNAVAILABLE", refused.code());
    }

    @Test void theJanitorForgetsContactsDigestsAndOldAttempts() throws Exception {
        submit(session(account()), null, Map.of("category", "OTHER", "content", "留个联系方式", "attachAccount", false, "contact", "电话 123")).andExpect(status().isCreated());
        long now = System.currentTimeMillis(), old = now - (properties.contactRetentionDays() + 1) * FeedbackService.DAY;
        feedback.sweep(now);
        assertEquals("电话 123", db.queryForObject("SELECT contact FROM feedback", String.class), "Open feedback keeps its contact");
        db.update("UPDATE feedback SET status='RESOLVED', updated_at_ms=?, created_at_ms=?", old, old);
        db.update("UPDATE feedback_attempt SET attempted_at_ms=?", old);
        feedback.sweep(now);
        var row = db.queryForMap("SELECT contact,dedupe_key FROM feedback");
        assertNull(row.get("CONTACT"));
        assertNull(row.get("DEDUPE_KEY"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM feedback_attempt", Integer.class));
    }

    @Test void challengesExpireAndMustWait() {
        var clock = new AtomicLong(1_000_000L);
        var strict = new FeedbackProperties(true, true, 10, 3, 10, 60, 8, java.time.Duration.ofSeconds(3), java.time.Duration.ofMinutes(30), 30);
        var challenges = new FeedbackChallenges(keys, db, strict, clock::get);
        var early = challenges.issue();
        assertEquals(8, early.difficulty());
        assertEquals(3000, early.minWaitMs());
        String nonce = solve(early.token(), 8);
        clock.addAndGet(1000);
        assertThrows(ProcessingException.class, () -> challenges.consume(early.token(), nonce), "Sent faster than a person can type");
        clock.addAndGet(31 * 60_000L);
        assertThrows(ProcessingException.class, () -> challenges.consume(early.token(), nonce), "Expired");
        var fresh = challenges.issue();
        String freshNonce = solve(fresh.token(), 8);
        clock.addAndGet(5000);
        challenges.consume(fresh.token(), freshNonce);
        assertThrows(ProcessingException.class, () -> challenges.consume(fresh.token(), freshNonce), "Used once only");
        assertEquals(8, FeedbackChallenges.leadingZeroBits(new byte[] {0, (byte) 0x80}));
        assertEquals(12, FeedbackChallenges.leadingZeroBits(new byte[] {0, 0x08}));
        assertEquals(0, FeedbackChallenges.leadingZeroBits(new byte[] {(byte) 0xff}));
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------------

    private ResultActions anonymous(String address, String content) throws Exception {
        String token = challenge();
        return submit(null, address, Map.of("category", "OTHER", "content", content, "challenge", token, "nonce", solve(token, properties.challengeDifficulty())));
    }

    private String challenge() throws Exception {
        var node = body(mvc.perform(get("/api/feedback/challenge")).andExpect(status().isOk()));
        assertEquals(properties.challengeDifficulty(), node.path("difficulty").asInt());
        return node.path("token").asString();
    }

    static String solve(String token, int difficulty) {
        for (long nonce = 0; ; nonce++)
            if (FeedbackChallenges.leadingZeroBits(FeedbackChallenges.sha256(token + ":" + nonce)) >= difficulty) return Long.toString(nonce);
    }
    private static String wrongNonce(String token) {
        for (long nonce = 0; ; nonce++)
            if (FeedbackChallenges.leadingZeroBits(FeedbackChallenges.sha256(token + ":" + nonce)) == 0) return Long.toString(nonce);
    }

    private ResultActions submit(MockHttpSession session, String address, Map<String, ?> body) throws Exception {
        var request = csrf(post("/api/feedback"), session).contentType("application/json").content(json.writeValueAsString(body));
        if (address != null) request.with(r -> { r.setRemoteAddr(address); return r; });
        return mvc.perform(request);
    }

    private MockHttpServletRequestBuilder csrf(MockHttpServletRequestBuilder request, MockHttpSession session) throws Exception {
        var csrf = mvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn().getResponse();
        if (session != null) request.session(session);
        return request.cookie(csrf.getCookie("XSRF-TOKEN")).header("X-XSRF-TOKEN", json.readTree(csrf.getContentAsString()).path("token").asString());
    }

    private void expectCode(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code));
    }

    private JsonNode body(ResultActions result) throws Exception { return json.readTree(result.andReturn().getResponse().getContentAsString()); }

    private String account() {
        String name = "fb-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.create(name, "FeedbackFixturePassword123!", "USER", null, "ADMIN", null, false);
        return name;
    }

    private static MockHttpSession session(String username) {
        var session = new MockHttpSession();
        var auth = UsernamePasswordAuthenticationToken.authenticated(username, null, AuthorityUtils.createAuthorityList("ROLE_USER"));
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(auth));
        return session;
    }

}
