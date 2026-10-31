package com.smartcloset.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * Per-user resource ceilings and request body sizes (issue #128, docs/security/安全架构专项设计说明书.md 第 2 节).
 * Defaults are far above normal use; 0 or a negative value switches a ceiling off.
 *
 * @param maxGarmentsPerUser          garments an account keeps outside the trash (drafts included)
 * @param maxStoragePerUser           picture bytes stored for an account (workflow images and batch originals)
 * @param uploadsPerMinute            picture uploads an account may send in any 60 seconds
 * @param maxBodySize                 body of an ordinary JSON/text API request; multipart uploads use spring.servlet.multipart
 * @param authMaxBodySize             body of /api/auth/** requests, which anonymous callers can reach
 * @param agentConcurrentRunsPerUser  assistant replies running at the same time for one account, across conversations
 */
@ConfigurationProperties("closet.limits")
public record ResourceLimitProperties(Integer maxGarmentsPerUser, DataSize maxStoragePerUser, Integer uploadsPerMinute,
        DataSize maxBodySize, DataSize authMaxBodySize, Integer agentConcurrentRunsPerUser) {
    public ResourceLimitProperties {
        if (maxGarmentsPerUser == null) maxGarmentsPerUser = 5000;
        if (maxStoragePerUser == null) maxStoragePerUser = DataSize.ofGigabytes(20);
        if (uploadsPerMinute == null) uploadsPerMinute = 120;
        if (maxBodySize == null) maxBodySize = DataSize.ofMegabytes(1);
        if (authMaxBodySize == null) authMaxBodySize = DataSize.ofKilobytes(16);
        if (agentConcurrentRunsPerUser == null) agentConcurrentRunsPerUser = 3;
    }
    public static ResourceLimitProperties defaults() { return new ResourceLimitProperties(null, null, null, null, null, null); }
}
