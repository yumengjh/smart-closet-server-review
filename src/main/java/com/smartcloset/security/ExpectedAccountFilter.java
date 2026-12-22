package com.smartcloset.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Issue #160: browser tabs share one session cookie, so a tab opened as A keeps showing A after another tab signs in as B,
 * and its next submit would run as B. The page therefore names the account it was loaded for in {@code X-Closet-Account};
 * a write whose header differs from the authenticated account is refused with 409 ACCOUNT_MISMATCH before anything is saved
 * or any quota is spent. The server's own authentication still decides what the request may do, the header can only make a
 * request fail, never widen it. A request without the header, an anonymous one (it gets its normal 401) and the sign-in
 * entries pass through unchanged.
 */
final class ExpectedAccountFilter extends OncePerRequestFilter {
    static final String HEADER = "X-Closet-Account";
    private static final Set<String> READ_ONLY = Set.of("GET", "HEAD", "OPTIONS", "TRACE");
    private static final Set<String> SIGN_IN = Set.of("/api/auth/login", "/api/auth/reactivate", "/api/auth/register", "/api/auth/portable-login");

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        String expected = request.getHeader(HEADER);
        if (expected != null && !READ_ONLY.contains(request.getMethod()) && !SIGN_IN.contains(path(request))) {
            String actual = ClosetIdentity.username();
            if (actual != null && !actual.equals(expected)) {
                response.setStatus(409); response.setContentType("application/json"); response.setCharacterEncoding("UTF-8");
                response.setHeader("Cache-Control", "no-store");
                response.getWriter().write("{\"code\":\"ACCOUNT_MISMATCH\",\"message\":\"当前登录账号已在其他窗口切换，本次提交没有执行。请重新加载页面后再试。\"}");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private static String path(HttpServletRequest request) {
        try { return org.springframework.web.util.UriUtils.decode(request.getRequestURI().substring(request.getContextPath().length()), java.nio.charset.StandardCharsets.UTF_8); }
        catch (IllegalArgumentException e) { return ""; }
    }
}
