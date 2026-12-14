package com.smartcloset.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.regex.Pattern;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Native app version gate (docs/design/2026-11-21-原生应用：Capacitor双端设计.md, N6). The iOS and Android apps bundle their
 * own copy of the web front end, so an old install can keep calling a newer server. Each app request names itself in
 * {@code X-Closet-Client: ios|android/<x.y.z>}; when {@code closet.app.min-version} is set, an app older than that gets 426
 * APP_UPDATE_REQUIRED. The browser never sends the header, a malformed header counts as absent, CORS preflights and
 * {@code /api/health} always pass, and an empty setting (the default) turns the gate off. The header is never logged.
 */
final class AppClientGate extends OncePerRequestFilter {
    static final String HEADER = "X-Closet-Client";
    private static final Pattern VERSION = Pattern.compile("[0-9]+(?:\\.[0-9]+){2}");
    private static final Pattern CLIENT = Pattern.compile("(?:ios|android)/(" + VERSION.pattern() + ")");
    private static final PathPatternRequestMatcher API = PathPatternRequestMatcher.withDefaults().matcher("/api/**");
    private static final PathPatternRequestMatcher HEALTH = PathPatternRequestMatcher.withDefaults().matcher("/api/health");
    private static final String BODY = "{\"code\":\"APP_UPDATE_REQUIRED\",\"message\":\"鱼搭有新版本，请更新后继续使用。\"}";

    private final BigInteger[] minimum;

    AppClientGate(String minVersion) {
        String value = minVersion.trim();
        if (!value.isEmpty() && !VERSION.matcher(value).matches())
            throw new IllegalArgumentException("closet.app.min-version must look like 1.2.3");
        this.minimum = value.isEmpty() ? null : parse(value);
    }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return minimum == null || "OPTIONS".equals(request.getMethod()) || !API.matches(request) || HEALTH.matches(request);
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(HEADER);
        var client = CLIENT.matcher(header == null ? "" : header);
        if (client.matches() && Arrays.compare(parse(client.group(1)), minimum) < 0) {
            response.setStatus(426);
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            response.setHeader("Cache-Control", "no-store");
            response.getWriter().write(BODY);
            return;
        }
        chain.doFilter(request, response);
    }

    private static BigInteger[] parse(String version) {
        return Arrays.stream(version.split("\\.")).map(BigInteger::new).toArray(BigInteger[]::new);
    }
}
