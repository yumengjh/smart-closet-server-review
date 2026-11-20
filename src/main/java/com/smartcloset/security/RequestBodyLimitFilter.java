package com.smartcloset.security;

import com.smartcloset.analytics.AnalyticsSettings;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Issue #128: body ceiling of ordinary API requests, checked before anything parses the body (login and registration are
 * reachable without an account). Multipart uploads keep their own, much larger ceiling (spring.servlet.multipart) and the
 * management API its own 64 KiB check, so both are skipped here. A declared Content-Length over the ceiling is refused
 * without reading; a body of unknown length (chunked) is read up to the ceiling and refused once it passes it.
 * Not a bean on purpose: it runs inside the closet security chain after the CORS filter, so a browser on the separate
 * front-end origin can read the 413.
 */
public class RequestBodyLimitFilter extends OncePerRequestFilter {
    private final long maxBody;
    private final long maxAuthBody;
    public RequestBodyLimitFilter(long maxBody, long maxAuthBody) { this.maxBody = maxBody; this.maxAuthBody = maxAuthBody; }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (!path.startsWith("/api/") || path.startsWith("/api/manage/")) return true;
        String type = request.getContentType();
        return type != null && type.toLowerCase(Locale.ROOT).startsWith("multipart/");
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        long limit = path.startsWith("/api/auth/") ? maxAuthBody : maxBody;
        if ("/api/t".equals(path)) limit = limit > 0 ? Math.min(limit, AnalyticsSettings.MAX_REQUEST_BYTES) : AnalyticsSettings.MAX_REQUEST_BYTES;
        if (limit <= 0) { chain.doFilter(request, response); return; }
        long declared = request.getContentLengthLong();
        if (declared > limit) { refuse(response, limit); return; }
        if (declared >= 0 || !hasUnknownLengthBody(request)) { chain.doFilter(request, response); return; }
        byte[] body = readAtMost(request.getInputStream(), limit);
        if (body == null) { refuse(response, limit); return; }
        chain.doFilter(new CachedBody(request, body), response);
    }
    private static boolean hasUnknownLengthBody(HttpServletRequest request) {
        String encoding = request.getHeader("Transfer-Encoding");
        return encoding != null && !encoding.isBlank();
    }
    /** The whole body, or null when it is longer than {@code limit}. */
    static byte[] readAtMost(InputStream input, long limit) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = input.read(buffer)) != -1; ) {
            if (out.size() + (long) n > limit) return null;
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }
    private static void refuse(HttpServletResponse response, long limit) throws IOException {
        response.setStatus(413);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Connection", "close");
        response.getWriter().write("{\"code\":\"REQUEST_TOO_LARGE\",\"message\":\"请求内容过大（上限 "
                + ResourceLimits.size(limit) + "），请精简内容后重试。\"}");
    }

    static final class CachedBody extends HttpServletRequestWrapper {
        private final byte[] body;
        CachedBody(HttpServletRequest request, byte[] body) { super(request); this.body = body; }
        @Override public ServletInputStream getInputStream() {
            var input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public boolean isFinished() { return input.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
                @Override public int read() { return input.read(); }
                @Override public int read(byte[] b, int off, int len) { return input.read(b, off, len); }
            };
        }
        @Override public BufferedReader getReader() {
            String charset = getCharacterEncoding();
            return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(body),
                    charset == null ? StandardCharsets.UTF_8 : java.nio.charset.Charset.forName(charset)));
        }
        @Override public int getContentLength() { return body.length; }
        @Override public long getContentLengthLong() { return body.length; }
    }
}
