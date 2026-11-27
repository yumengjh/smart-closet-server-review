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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/** Issue #129 over HTTP: a full day answers 429 with a Chinese message, no account details and Retry-After until midnight. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.import=optional:file:./target/no-local-secrets.yml", "closet.model-path=target/absent.onnx",
        "closet.account.registration=OPEN", "closet.account.register-per-address-hourly=1000",
        "closet.account.register-daily-limit=1", "closet.account.new-account.hours=24"})
class RegistrationDailyLimitApiTest {
    @TempDir static Path storage;
    @DynamicPropertySource static void config(DynamicPropertyRegistry p) { p.add("closet.storage-dir", () -> storage.toString()); }
    @LocalServerPort int port;
    @Autowired RegistrationService registrations;
    @Autowired QuotaPolicy quotas;
    @Autowired JdbcTemplate jdbc;
    static final JsonMapper JSON = JsonMapper.builder().build();

    HttpResponse<String> register(String username) throws Exception {
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        var csrf = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/csrf")).build(), HttpResponse.BodyHandlers.ofString());
        var body = JSON.writeValueAsString(Map.of("username", username, "password", "RegisteredPassword123!"));
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/register"))
                .header("Content-Type", "application/json").header("X-XSRF-TOKEN", JSON.readTree(csrf.body()).path("token").asText())
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void fullDayAnswers429WithoutAccountDetails() throws Exception {
        String first = "day-" + UUID.randomUUID().toString().substring(0, 8), second = "day-" + UUID.randomUUID().toString().substring(0, 8);
        var accepted = register(first);
        assertEquals(200, accepted.statusCode(), accepted.body());
        assertTrue(quotas.isNewAccount(first));
        var rejected = register(second);
        assertEquals(429, rejected.statusCode(), rejected.body());
        var json = JSON.readTree(rejected.body());
        assertEquals("REGISTRATION_DAILY_LIMIT", json.path("code").asText());
        assertEquals("今天的注册名额已满，请明天再试。", json.path("message").asText());
        assertFalse(rejected.body().contains(first), "no other account is named");
        long retry = Long.parseLong(rejected.headers().firstValue("Retry-After").orElseThrow());
        assertTrue(retry >= 1 && retry <= 24 * 3600, "until the next midnight: " + retry);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM closet_user WHERE username=?", Integer.class, second));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM account_event WHERE username=? OR actor=?", Integer.class, second, second));
        // The new-account period applies to the account that did register.
        assertEquals(15, quotas.imageDailyLimit(first));
        assertEquals(10, quotas.agentDailyLimit(first));
    }
}
