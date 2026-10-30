package com.smartcloset.security;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.junit.jupiter.api.Assertions.*;

/** Issue #160: a stale tab names the account it was loaded for; the server refuses writes for any other account. */
class ExpectedAccountFilterTest {
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    private static void signIn(String name) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(name, null, List.of()));
    }
    private MockHttpServletResponse run(String method, String path, String expected) throws Exception {
        var request = new MockHttpServletRequest(method, path);
        if (expected != null) request.addHeader(ExpectedAccountFilter.HEADER, expected);
        var response = new MockHttpServletResponse(); var chain = new MockFilterChain();
        new ExpectedAccountFilter().doFilter(request, response, chain);
        response.setCharacterEncoding("UTF-8");
        if (response.getStatus() == 200) assertSame(request, chain.getRequest(), "request must reach the application");
        else assertNull(chain.getRequest(), "a refused request must not reach the application");
        return response;
    }

    @Test void writeForAnotherAccountIsRefusedBeforeItRuns() throws Exception {
        signIn("bob");
        for (String method : new String[]{"POST", "PUT", "PATCH", "DELETE"}) {
            var response = run(method, "/api/closet/quick-intakes", "alice");
            assertEquals(409, response.getStatus(), method);
            assertTrue(response.getContentAsString().contains("ACCOUNT_MISMATCH"));
            assertEquals("no-store", response.getHeader("Cache-Control"));
        }
        assertEquals(409, run("PUT", "/api/me/wearer-profile", "alice").getStatus());
    }

    @Test void matchingMissingAndReadOnlyRequestsPassThrough() throws Exception {
        signIn("bob");
        assertEquals(200, run("POST", "/api/closet/garments", "bob").getStatus());
        assertEquals(200, run("POST", "/api/closet/garments", null).getStatus());
        assertEquals(200, run("GET", "/api/closet/garments", "alice").getStatus());
        assertEquals(200, run("OPTIONS", "/api/closet/garments", "alice").getStatus());
    }

    @Test void usernamesAreComparedExactly() throws Exception {
        signIn("Bob");
        assertEquals(409, run("POST", "/api/closet/garments", "bob").getStatus());
        assertEquals(409, run("POST", "/api/closet/garments", "").getStatus());
    }

    @Test void anonymousAndSignInRequestsKeepTheirOwnAnswers() throws Exception {
        assertEquals(200, run("POST", "/api/closet/garments", "alice").getStatus(), "anonymous: the route rules answer 401");
        signIn("bob");
        for (String path : new String[]{"/api/auth/login", "/api/auth/register", "/api/auth/portable-login", "/api/auth/%6Cogin"})
            assertEquals(200, run("POST", path, "alice").getStatus(), path);
    }
}
