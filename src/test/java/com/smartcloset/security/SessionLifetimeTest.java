package com.smartcloset.security;

import static org.junit.jupiter.api.Assertions.*;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/** Sessions have a server-side absolute lifetime on top of the idle timeout (#132); configured short here. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.import=optional:file:./target/no-local-secrets.yml", "closet.model-path=target/absent.onnx",
        "closet.account.session-absolute-lifetime=2s"})
class SessionLifetimeTest {
    @TempDir static Path storage;
    @DynamicPropertySource static void config(DynamicPropertyRegistry p) { p.add("closet.storage-dir", () -> storage.toString()); }
    @LocalServerPort int port;
    @Autowired ClosetAccountService accounts;
    static final JsonMapper JSON = JsonMapper.builder().build();

    @Test void sessionsExpireAfterTheAbsoluteLifetimeEvenWhenActive() throws Exception {
        String user = "life-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.create(user, "RegisteredPassword123!", "USER", null, "ADMIN", null, false);
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        var base = "http://127.0.0.1:" + port;
        var csrf = client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf")).build(), HttpResponse.BodyHandlers.ofString());
        var login = client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/login")).header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", JSON.readTree(csrf.body()).path("token").asText())
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("username", user, "password", "RegisteredPassword123!")))).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, login.statusCode(), login.body());
        var me = HttpRequest.newBuilder(URI.create(base + "/api/auth/me")).build();
        assertEquals(200, client.send(me, HttpResponse.BodyHandlers.ofString()).statusCode());
        Thread.sleep(2300); // keeps being "used" would renew an idle timeout, not the absolute one
        assertEquals(401, client.send(me, HttpResponse.BodyHandlers.ofString()).statusCode());
        // signing in again works: the stale session is dropped, not a login blocker
        var csrf2 = client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf")).build(), HttpResponse.BodyHandlers.ofString());
        var again = client.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/login")).header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", JSON.readTree(csrf2.body()).path("token").asText())
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("username", user, "password", "RegisteredPassword123!")))).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, again.statusCode(), again.body());
    }
}
