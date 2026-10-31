package com.smartcloset.security;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Puts the upload ceilings of issue #128 in front of every picture upload of the closet API (not the management API). */
@Configuration
public class ResourceLimitWebConfiguration implements WebMvcConfigurer {
    private final ResourceLimits limits;
    public ResourceLimitWebConfiguration(ResourceLimits limits) { this.limits = limits; }
    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new UploadLimitInterceptor(limits)).addPathPatterns("/api/**").excludePathPatterns("/api/manage/**");
    }
}
