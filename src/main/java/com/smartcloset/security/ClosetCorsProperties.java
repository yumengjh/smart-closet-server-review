package com.smartcloset.security;

import java.net.URI;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("closet.cors")
public record ClosetCorsProperties(List<String> allowedOrigins) {
    /** capacitor:// is the iOS app's page origin (docs/design/2026-11-21-原生应用：Capacitor双端设计.md 4.2); Android uses https. */
    private static final java.util.Set<String> SCHEMES = java.util.Set.of("http", "https", "capacitor");

    public ClosetCorsProperties {
        allowedOrigins = allowedOrigins == null ? List.of() : allowedOrigins.stream().filter(s -> !s.isBlank()).map(String::trim).toList();
        for (String origin : allowedOrigins) {
            URI uri = URI.create(origin);
            String scheme = uri.getScheme();
            if (scheme == null || !SCHEMES.contains(scheme) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                    || !uri.getRawPath().isEmpty() || origin.contains("*"))
                throw new IllegalArgumentException("CORS origins must be exact HTTP(S) or capacitor:// origins without paths or wildcards");
        }
    }
}
