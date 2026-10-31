package com.smartcloset.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Set;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Issue #128: every multipart picture upload under /api passes here after the file is parsed (size already capped by
 * spring.servlet.multipart) and before the controller saves or queues anything. All uploads count against the
 * per-minute window; uploads that keep the picture also face the storage ceiling, and those that can add closet
 * garments face the garment ceiling. A path not listed below is treated as one that keeps the picture.
 */
public class UploadLimitInterceptor implements HandlerInterceptor {
    /** Uploads that can create new garments (drafts included). */
    static final Set<String> NEW_GARMENTS = Set.of("/api/closet/garments", "/api/closet/quick-intakes", "/api/closet/batches",
            "/api/closet/batches/*/sources", "/api/workflows");
    /** Uploads used only as a query: nothing is kept, so only the per-minute window applies. */
    static final Set<String> QUERY_ONLY = Set.of("/api/garments/search", "/api/garments/search-by-image", "/api/ootd/poses/extract");
    private static final AntPathMatcher PATHS = new AntPathMatcher();
    private static final org.springframework.web.util.UrlPathHelper PATH_HELPER = new org.springframework.web.util.UrlPathHelper();
    private final ResourceLimits limits;
    public UploadLimitInterceptor(ResourceLimits limits) { this.limits = limits; }

    @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        var parts = multipart(request);
        if (parts == null || parts.getFileMap().isEmpty()) return true;
        String owner = ClosetIdentity.username();
        if (owner == null) return true;
        long bytes = parts.getFileMap().values().stream().mapToLong(f -> Math.max(f.getSize(), 0)).sum();
        String path = PATH_HELPER.getPathWithinApplication(request);
        if (matches(NEW_GARMENTS, path)) limits.checkGarments(owner, 1);
        if (!matches(QUERY_ONLY, path)) limits.checkStorage(owner, bytes);
        limits.recordUpload(owner, bytes);
        return true;
    }
    private static MultipartHttpServletRequest multipart(HttpServletRequest request) {
        return request instanceof MultipartHttpServletRequest m ? m
                : org.springframework.web.util.WebUtils.getNativeRequest(request, MultipartHttpServletRequest.class);
    }
    static boolean matches(Set<String> patterns, String path) {
        String clean = path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
        return patterns.stream().anyMatch(p -> PATHS.match(p, clean));
    }
}
