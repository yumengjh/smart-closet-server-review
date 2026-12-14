package com.smartcloset.security;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class AppClientGateTest {
    private static final String AUTH = "/api/auth/me";
    private static final String OLD = "ios/1.9.99";
    private final AppClientGate gate = new AppClientGate("1.10.0");

    @Test void emptyMinimumDisablesGate() throws Exception {
        assertPasses(new AppClientGate(""), "GET", AUTH, OLD);
    }

    @Test void rejectsOlderIosAndAndroidVersions() throws Exception {
        for (String header : List.of(OLD, "android/1.9.99")) {
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();
            gate.doFilter(request("GET", AUTH, header), response, chain);

            assertNull(chain.getRequest());
            assertEquals(426, response.getStatus());
            assertEquals("no-store", response.getHeader("Cache-Control"));
            assertTrue(response.getContentType().startsWith("application/json"));
            var body = JsonMapper.builder().build().readTree(response.getContentAsString());
            assertEquals("APP_UPDATE_REQUIRED", body.path("code").asText());
            assertEquals("鱼搭有新版本，请更新后继续使用。", body.path("message").asText());
        }
    }

    @Test void acceptsMinimumAndNewerVersions() throws Exception {
        for (String header : List.of("ios/1.10.0", "android/1.10.1", "ios/1.11.0", "android/2.0.0", "ios/123456789012.0.0")) {
            assertPasses(gate, "GET", AUTH, header);
        }
    }

    @Test void treatsMalformedHeadersLikeAnAbsentHeader() throws Exception {
        for (String header : List.of("", "web/1.0.0", "IOS/1.0.0", "ios/1", "android/1.2", "ios/1.0.0-beta",
                "ios/1.0.0.0", "ios/-1.0.0", "ios/1.0.0, android/1.0.0")) {
            assertPasses(gate, "GET", AUTH, header);
        }
        assertPasses(gate, "GET", AUTH, null);
    }

    @Test void healthOptionsAndNonApiRoutesBypassGate() throws Exception {
        assertPasses(gate, "GET", "/api/health", OLD);
        assertPasses(gate, "OPTIONS", AUTH, OLD);
        assertPasses(gate, "GET", "/index.html", OLD);
    }

    @Test void rejectsInvalidMinimumAtStartup() {
        assertThrows(IllegalArgumentException.class, () -> new AppClientGate("1.10"));
    }

    private static void assertPasses(AppClientGate gate, String method, String path, String header) throws Exception {
        var request = request(method, path, header);
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        gate.doFilter(request, response, chain);
        assertSame(request, chain.getRequest(), () -> method + " " + path + " " + header);
        assertEquals(200, response.getStatus());
    }

    private static MockHttpServletRequest request(String method, String path, String header) {
        var request = new MockHttpServletRequest(method, path);
        if (header != null) request.addHeader(AppClientGate.HEADER, header);
        return request;
    }
}
