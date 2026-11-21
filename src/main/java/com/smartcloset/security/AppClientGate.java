package com.smartcloset.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.regex.Pattern;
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
    private static final Pattern VERSION = Pattern.compile("\\d{1,6}(?:\\.\\d{1,6}){0,2}");
    private static final Pattern CLIENT = Pattern.compile("(?:ios|android)/(" + VERSION.pattern() + ")");
    private static final String BODY = "{\"code\":\"APP_UPDATE_REQUIRED\",\"message\":\"鱼搭有新版本，请更新后继续使用。\"}";

    private final int[] minimum;

    AppClientGate(String minVersion) {
        String value = minVersion == null ? "" : minVersion.trim();
        if (!value.isEmpty() && !VERSION.matcher(value).matches())
            throw new IllegalArgumentException("closet.app.min-version must look like 1.2.3");
        this.minimum = value.isEmpty() ? null : parse(value);
    }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        if (minimum == null || "OPTIONS".equals(request.getMethod())) return true;
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !path.startsWith("/api/") || path.equals("/api/health");
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        int[] version = clientVersion(request.getHeader(HEADER));
        if (version != null && compare(version, minimum) < 0) {
            response.setStatus(426); response.setContentType("application/json"); response.setCharacterEncoding("UTF-8");
            response.setHeader("Cache-Control", "no-store");
            response.getWriter().write(BODY);
            return;
        }
        chain.doFilter(request, response);
    }

    /** The app's version, or null when the header is absent or malformed (both mean "not an app request"). */
    static int[] clientVersion(String header) {
        if (header == null) return null;
        var match = CLIENT.matcher(header.trim());
        return match.matches() ? parse(match.group(1)) : null;
    }

    private static int[] parse(String version) {
        String[] parts = version.split("\\.");
        int[] numbers = new int[3];
        for (int i = 0; i < parts.length; i++) numbers[i] = Integer.parseInt(parts[i]);
        return numbers;
    }

    static int compare(int[] a, int[] b) {
        for (int i = 0; i < 3; i++) if (a[i] != b[i]) return Integer.compare(a[i], b[i]);
        return 0;
    }
}
