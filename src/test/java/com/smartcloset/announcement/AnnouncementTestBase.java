package com.smartcloset.announcement;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.smartcloset.announcement.AnnouncementAudience.Audience;
import com.smartcloset.announcement.Announcements.Placement;
import com.smartcloset.security.ClosetAccountService;
import jakarta.servlet.Filter;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Shared fixtures for the announcement tests (design 2026-12-17 9.5): one Spring context, clean tables, sessions, events. */
@SpringBootTest(properties = {"spring.config.import=optional:file:./target/no-local-secrets.yml", "closet.model-path=target/absent.onnx",
        "closet.management.enabled=false"})
abstract class AnnouncementTestBase {
    static final long DAY = 86_400_000L;
    @TempDir static Path storage;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) { p.add("closet.storage-dir", storage::toString); }

    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter security;
    @Autowired ObjectMapper json;
    @Autowired ClosetAccountService accounts;
    @Autowired Announcements announcements;
    @Autowired AnnouncementEvents events;
    @Autowired AnnouncementStats stats;
    @Autowired JdbcTemplate db;
    MockMvc mvc;

    @BeforeEach void cleanSlate() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(security).build();
        db.update("DELETE FROM announcement");
        for (var e : Map.of("POPUP", "ONCE", "TOP_BAR", "UNTIL_CLOSED", "TODAY_BANNER", "UNTIL_CLOSED", "TRY_BANNER", "UNTIL_CLOSED", "LOGIN", "EVERY_OPEN", "INBOX", "EVERY_OPEN").entrySet())
            db.update("UPDATE announcement_slot SET enabled=TRUE,max_items=?,default_frequency=? WHERE slot_key=?", e.getKey().equals("INBOX") ? 0 : 1, e.getValue(), e.getKey());
        announcements.invalidate();
    }

    String account() {
        String name = "an-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.create(name, "AnnouncementFixture123!", "USER", null, "ADMIN", null, false);
        return name;
    }

    static MockHttpSession session(String username, String role) {
        var session = new MockHttpSession();
        var auth = UsernamePasswordAuthenticationToken.authenticated(username, null, AuthorityUtils.createAuthorityList("ROLE_" + role));
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(auth));
        return session;
    }
    static MockHttpSession session(String username) { return session(username, "USER"); }

    static Placement at(String slot, String frequency) { return new Placement(slot, frequency); }

    Audience audience(String... conditions) { return audience(List.of(), conditions); }
    Audience audience(List<String> testers, String... conditions) {
        return new Audience(1, java.util.Arrays.stream(conditions).map(json::readTree).toList(), testers);
    }

    /** A draft with the given placements, not yet published. */
    Announcements.Managed draft(String level, int weight, Audience audience, Placement... placements) {
        long now = System.currentTimeMillis();
        return announcements.create(new Announcements.Fields("T-" + UUID.randomUUID().toString().substring(0, 6), "摘要", "正文", level, null, null, weight,
                now - 1000, now + DAY, List.of(placements), audience), "tester");
    }

    Announcements.Managed publish(String level, int weight, Audience audience, Placement... placements) {
        var d = draft(level, weight, audience, placements);
        return announcements.publish(d.id(), d.revision(), "tester");
    }
    Announcements.Managed publish(Placement... placements) { return publish("INFO", 0, null, placements); }

    void invalidate() { announcements.invalidate(); }

    JsonNode active(MockHttpSession session, String platform, String webVersion) throws Exception {
        String query = (platform == null ? "" : "platform=" + platform + "&") + (webVersion == null ? "" : "webVersion=" + webVersion);
        return body(mvc.perform(get("/api/announcements/active?" + query).session(session)).andExpect(status().isOk()));
    }
    JsonNode active(MockHttpSession session) throws Exception { return active(session, null, null); }

    /** Posts one batch of events with the CSRF token; session may be null (signed out). */
    ResultActions report(MockHttpSession session, String address, String platform, String... events) throws Exception {
        var csrf = mvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn().getResponse();
        var request = post("/api/announcements/events").contentType("application/json").cookie(csrf.getCookie("XSRF-TOKEN"))
                .header("X-XSRF-TOKEN", json.readTree(csrf.getContentAsString()).path("token").asString())
                .content("{\"platform\":\"" + platform + "\",\"events\":[" + String.join(",", events) + "]}");
        if (session != null) request.session(session);
        if (address != null) request.with(r -> { r.setRemoteAddr(address); return r; });
        return mvc.perform(request);
    }
    static String event(Announcements.Managed a, String slot, String type) {
        return "{\"id\":\"" + a.id() + "\",\"contentVersion\":" + a.contentVersion() + ",\"slot\":\"" + slot + "\",\"type\":\"" + type + "\"}";
    }
    void send(MockHttpSession session, String platform, Announcements.Managed a, String slot, String type) throws Exception {
        report(session, null, platform, event(a, slot, type)).andExpect(status().isNoContent());
    }

    JsonNode body(ResultActions result) throws Exception { return json.readTree(result.andReturn().getResponse().getContentAsString()); }
    static int size(JsonNode array) { return array.size(); }

    static byte[] png(int w, int h) throws Exception {
        var image = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", out);
        return out.toByteArray();
    }
}
