package com.smartcloset.security;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Issue #198: JSON answers are gzip-compressed for clients that accept it (the closet page sent 312 kB where gzip makes
 * 53 kB), and unchanged for clients that do not.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.import=optional:file:./target/no-local-secrets.yml", "closet.model-path=target/absent.onnx",
        "closet.account.login-max-failures-per-address=1000", "closet.cors.allowed-origins=https://closet.example.com"})
class ResponseCompressionApiTest {
    @TempDir static Path storage;
    @DynamicPropertySource static void config(DynamicPropertyRegistry p) { p.add("closet.storage-dir", () -> storage.toString()); }
    @LocalServerPort int port;
    @Autowired ClosetAccountService accounts;
    final HttpClient client = HttpClient.newHttpClient();
    final JsonMapper json = JsonMapper.builder().build();
    final Map<String, String> cookies = new LinkedHashMap<>();

    HttpResponse<byte[]> send(HttpRequest.Builder request) throws Exception {
        if (!cookies.isEmpty()) request.header("Cookie", String.join("; ", cookies.values()));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        for (String cookie : response.headers().allValues("set-cookie")) { String value = cookie.split(";", 2)[0]; cookies.put(value.split("=", 2)[0], value); }
        return response;
    }
    HttpRequest.Builder request(String path) { return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)); }

    void login() throws Exception {
        String user = "gzip-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.create(user, "InitialPassword123!", "USER");
        String token = json.readTree(send(request("/api/auth/csrf").GET()).body()).path("token").asText();
        var login = send(request("/api/auth/login").header("Content-Type", "application/json").header("X-XSRF-TOKEN", token)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("username", user, "password", "InitialPassword123!")))));
        assertEquals(200, login.statusCode(), new String(login.body(), StandardCharsets.UTF_8));
        // A new account changes its initial password before anything else is allowed.
        token = json.readTree(send(request("/api/auth/csrf").GET()).body()).path("token").asText();
        var changed = send(request("/api/auth/password").header("Content-Type", "application/json").header("X-XSRF-TOKEN", token)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("currentPassword", "", "newPassword", "ChangedPassword456!")))));
        assertEquals(204, changed.statusCode());
    }

    @Test void jsonIsGzippedForClientsThatAcceptItAndPlainOtherwise() throws Exception {
        login();
        var plain = send(request("/api/agent/help").GET());
        assertEquals(200, plain.statusCode());
        assertTrue(plain.headers().firstValue("content-encoding").isEmpty(), "no Accept-Encoding, no compression");
        assertTrue(plain.body().length > 1024, "large enough to be compressed: " + plain.body().length);

        var gzipped = send(request("/api/agent/help").header("Accept-Encoding", "gzip").GET());
        assertEquals(200, gzipped.statusCode());
        assertEquals("gzip", gzipped.headers().firstValue("content-encoding").orElse(null));
        assertTrue(gzipped.headers().allValues("vary").stream().anyMatch(v -> v.toLowerCase().contains("accept-encoding")), "caches keep both forms apart");
        byte[] inflated;
        try (var in = new GZIPInputStream(new ByteArrayInputStream(gzipped.body()))) { inflated = in.readAllBytes(); }
        assertArrayEquals(plain.body(), inflated, "the same JSON once inflated");
        assertTrue(gzipped.body().length * 2 < plain.body().length, gzipped.body().length + " of " + plain.body().length + " bytes");

        // Cross-origin answers keep Vary: Origin next to Accept-Encoding, so no cache hands one origin's CORS headers to another.
        var cross = send(request("/api/agent/help").header("Origin", "https://closet.example.com").header("Accept-Encoding", "gzip").GET());
        var vary = String.join(",", cross.headers().allValues("vary")).toLowerCase();
        assertTrue(vary.contains("origin") && vary.contains("accept-encoding"), "vary: " + vary);

        // Small answers stay as they are (below min-response-size, compression costs more than it saves).
        var small = send(request("/api/auth/me").header("Accept-Encoding", "gzip").GET());
        assertEquals(200, small.statusCode());
        assertTrue(small.headers().firstValue("content-encoding").isEmpty());
    }
}
