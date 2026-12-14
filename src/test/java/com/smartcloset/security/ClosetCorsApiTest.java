package com.smartcloset.security;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.util.LinkedHashMap;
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
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.import=optional:file:./target/no-local-secrets.yml", "closet.model-path=target/absent.onnx",
        "closet.cors.allowed-origins=" + ClosetCorsApiTest.ORIGIN + "," + ClosetCorsApiTest.CAPACITOR_ORIGIN,
        "CLOSET_COOKIE_SECURE=true", "closet.app.min-version=1.2.0"})
class ClosetCorsApiTest {
    @TempDir static Path storage;
    @DynamicPropertySource static void config(DynamicPropertyRegistry p) { p.add("closet.storage-dir", () -> storage.toString()); }
    @LocalServerPort int port;
    @Autowired ClosetAccountService accounts;
    @Autowired PortableLoginService portableLinks;
    final HttpClient client = HttpClient.newHttpClient();
    final JsonMapper json = JsonMapper.builder().build();
    final Map<String, String> cookies = new LinkedHashMap<>();
    static final String ORIGIN = "https://closet.example.com";
    static final String CAPACITOR_ORIGIN = "capacitor://app.closet.example.com";

    HttpRequest.Builder request(String path) {
        return request(path, ORIGIN);
    }
    HttpRequest.Builder request(String path, String origin) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).header("Origin", origin);
    }
    HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        if (!cookies.isEmpty()) request.header("Cookie", String.join("; ", cookies.values()));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        for (String cookie : response.headers().allValues("set-cookie")) {
            String value = cookie.split(";", 2)[0]; cookies.put(value.split("=", 2)[0], value);
        }
        return response;
    }
    void cors(HttpResponse<String> response) {
        cors(response, ORIGIN);
    }
    void cors(HttpResponse<String> response, String origin) {
        assertEquals(origin, response.headers().firstValue("access-control-allow-origin").orElseThrow());
        assertEquals("true", response.headers().firstValue("access-control-allow-credentials").orElseThrow());
        // Field names are case-insensitive; with compression on, Tomcat folds the list into one lower-case value (#198).
        assertTrue(response.headers().allValues("vary").stream().anyMatch(v -> v.toLowerCase(java.util.Locale.ROOT).contains("origin")), response.headers().allValues("vary").toString());
    }
    HttpResponse<String> post(String path, Object body, boolean withCsrf) throws Exception {
        var request = request(path).header("Content-Type", "application/json");
        if (withCsrf) {
            String token = json.readTree(send(request("/api/auth/csrf").GET()).body()).path("token").asText();
            request.header("X-XSRF-TOKEN", token);
        }
        return send(request.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))));
    }

    @Test void preflightDoesNotNeedASessionAndAllowsEveryClientTransport() throws Exception {
        for (String method : new String[]{"POST", "PUT", "PATCH", "DELETE"}) {
            var response = send(request("/api/closet/batches").header("Access-Control-Request-Method", method)
                    .header("Access-Control-Request-Headers", "content-type,x-xsrf-token,idempotency-key")
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
            assertEquals(200, response.statusCode(), response.body()); cors(response);
            assertTrue(response.headers().firstValue("access-control-allow-methods").orElseThrow().contains(method));
            assertTrue(response.headers().firstValue("access-control-allow-headers").orElseThrow().toLowerCase().contains("idempotency-key"));
        }
        var quick = send(request("/api/closet/quick-intakes").header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "idempotency-key,x-upload-owner,x-xsrf-token")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
        assertEquals(200, quick.statusCode(), quick.body()); cors(quick);
        assertTrue(quick.headers().firstValue("access-control-allow-headers").orElseThrow().toLowerCase().contains("x-upload-owner"));
    }

    @Test void capacitorPreflightAllowsVersionHeaderAndSessionCredentials() throws Exception {
        var preflight = send(request("/api/auth/login", CAPACITOR_ORIGIN)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "content-type,x-xsrf-token,x-closet-client")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
        assertEquals(200, preflight.statusCode(), preflight.body());
        cors(preflight, CAPACITOR_ORIGIN);
        assertTrue(preflight.headers().firstValue("access-control-allow-headers").orElseThrow()
                .toLowerCase(java.util.Locale.ROOT).contains("x-closet-client"));

        var outdated = send(request("/api/auth/login", CAPACITOR_ORIGIN)
                .header(AppClientGate.HEADER, "ios/1.1.9").POST(HttpRequest.BodyPublishers.noBody()));
        assertEquals(426, outdated.statusCode(), outdated.body());
        cors(outdated, CAPACITOR_ORIGIN);
        assertEquals("APP_UPDATE_REQUIRED", json.readTree(outdated.body()).path("code").asText());

        var csrf = send(request("/api/auth/csrf", CAPACITOR_ORIGIN).header(AppClientGate.HEADER, "ios/1.2.0").GET());
        assertEquals(200, csrf.statusCode(), csrf.body());
        cors(csrf, CAPACITOR_ORIGIN);
        String token = json.readTree(csrf.body()).path("token").asText();
        String user = "native-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.create(user, "InitialPassword123!", "USER");
        var login = send(request("/api/auth/login", CAPACITOR_ORIGIN)
                .header(AppClientGate.HEADER, "ios/1.2.0").header("X-XSRF-TOKEN", token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("username", user, "password", "InitialPassword123!")))));
        assertEquals(200, login.statusCode(), login.body());
        cors(login, CAPACITOR_ORIGIN);
        assertTrue(cookies.containsKey("YIXU_SESSION"));
        var session = send(request("/api/auth/me", CAPACITOR_ORIGIN).header(AppClientGate.HEADER, "ios/1.2.0").GET());
        assertEquals(200, session.statusCode(), session.body());
        cors(session, CAPACITOR_ORIGIN);
        assertEquals(user, json.readTree(session.body()).path("username").asText());
    }

    @Test void untrustedOriginsHeadersAndInternalCallbacksHaveNoCorsAccess() throws Exception {
        var evil = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/csrf"))
                .header("Origin", "https://evil.example.com").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, evil.statusCode()); assertTrue(evil.headers().firstValue("access-control-allow-origin").isEmpty());
        for (String path : new String[]{"/api/auth/login", "/api/agent/internal/tool"}) {
            var denied = send(request(path).header("Access-Control-Request-Method", "POST")
                    .header("Access-Control-Request-Headers", "authorization").method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
            assertEquals(403, denied.statusCode()); assertTrue(denied.headers().firstValue("access-control-allow-origin").isEmpty());
        }
    }
    @Test void crossOriginSessionAndCsrfPreserveBusinessAuthorizationAndCookieAttributes() throws Exception {
        var anonymous = send(request("/api/auth/me").GET()); assertEquals(401, anonymous.statusCode()); cors(anonymous);
        var csrf = send(request("/api/auth/csrf").GET()); cors(csrf);
        String xsrf = csrf.headers().allValues("set-cookie").stream().filter(s -> s.startsWith("XSRF-TOKEN=")).findFirst().orElseThrow();
        assertTrue(xsrf.contains("Secure") && xsrf.contains("SameSite=Lax"), xsrf);
        assertFalse(xsrf.contains("Domain="), xsrf);
        String user = "cors-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.create(user, "InitialPassword123!", "USER");
        var login = post("/api/auth/login", Map.of("username", user, "password", "InitialPassword123!"), true);
        assertEquals(200, login.statusCode(), login.body()); cors(login);
        String session = login.headers().allValues("set-cookie").stream().filter(s -> s.startsWith("YIXU_SESSION=")).findFirst().orElseThrow();
        assertTrue(session.contains("Secure") && session.contains("HttpOnly") && session.contains("SameSite=Lax"), session);
        assertFalse(session.contains("Domain="), session);
        var blocked = send(request("/api/closet/garments").GET()); assertEquals(403, blocked.statusCode()); cors(blocked);
        var noCsrf = post("/api/auth/password", Map.of("newPassword", "ChangedPassword456!"), false);
        assertEquals(403, noCsrf.statusCode()); cors(noCsrf); assertTrue(noCsrf.body().contains("CSRF_INVALID"));
        assertEquals(204, post("/api/auth/password", Map.of("currentPassword", "", "newPassword", "ChangedPassword456!"), true).statusCode());
        var garments = send(request("/api/closet/garments").GET()); assertEquals(200, garments.statusCode()); cors(garments);
        assertEquals(204, post("/api/auth/logout", Map.of(), true).statusCode());
        var expired = send(request("/api/auth/me").GET()); assertEquals(401, expired.statusCode()); cors(expired);
    }

    @Test void aStaleTabCannotWriteAsTheAccountSignedInElsewhere() throws Exception {
        var preflight = send(request("/api/me/wearer-profile").header("Access-Control-Request-Method", "PUT")
                .header("Access-Control-Request-Headers", "content-type,x-closet-account,x-xsrf-token").method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
        assertEquals(200, preflight.statusCode(), preflight.body()); cors(preflight);
        assertTrue(preflight.headers().firstValue("access-control-allow-headers").orElseThrow().toLowerCase().contains("x-closet-account"));
        String user = "stale-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.create(user, "InitialPassword123!", "USER");
        assertEquals(200, post("/api/auth/login", Map.of("username", user, "password", "InitialPassword123!"), true).statusCode());
        String token = json.readTree(send(request("/api/auth/csrf").GET()).body()).path("token").asText();
        // The tab was loaded as "someone-else"; the shared cookie now belongs to `user`, so the server refuses before running anything.
        var stale = send(request("/api/auth/password").header("Content-Type", "application/json").header("X-XSRF-TOKEN", token).header("X-Closet-Account", "someone-else")
                .POST(HttpRequest.BodyPublishers.ofString("{\"currentPassword\":\"\",\"newPassword\":\"ChangedPassword456!\"}")));
        assertEquals(409, stale.statusCode(), stale.body()); cors(stale); assertTrue(stale.body().contains("ACCOUNT_MISMATCH"));
        assertTrue(accounts.mustChange(user), "the refused request must not have changed the password");
        var current = send(request("/api/auth/password").header("Content-Type", "application/json").header("X-XSRF-TOKEN", token).header("X-Closet-Account", user)
                .POST(HttpRequest.BodyPublishers.ofString("{\"currentPassword\":\"\",\"newPassword\":\"ChangedPassword456!\"}")));
        assertEquals(204, current.statusCode(), current.body());
    }

    @Test void revokedPortableSessionsStillReturnReadableCrossOrigin401() throws Exception {
        String user = "revoke-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.create(user, "ChangedPassword456!", "USER");
        accounts.changePassword(user, "", "ChangedPassword456!");
        var grant = portableLinks.create(user, "ChangedPassword456!");
        var redeemed = post("/api/auth/portable-login", Map.of("token", grant.token()), true);
        assertEquals(200, redeemed.statusCode()); cors(redeemed);
        assertTrue(portableLinks.revoke(user, grant.id()));
        var expired = send(request("/api/auth/me").GET());
        assertEquals(401, expired.statusCode()); cors(expired);
    }
}
