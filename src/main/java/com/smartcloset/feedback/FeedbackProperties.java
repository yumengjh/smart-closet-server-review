package com.smartcloset.feedback;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code closet.feedback.*} (docs/design/2026-11-23-用户反馈：匿名提交与后台处理设计.md §8). {@code anonymousEnabled} is only the
 * initial value of the runtime switch in {@code feedback_setting}; the management platform decides afterwards.
 */
@ConfigurationProperties("closet.feedback")
public record FeedbackProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("true") boolean anonymousEnabled,
        @DefaultValue("10") int accountDaily,
        @DefaultValue("3") int anonymousAddressHourly,
        @DefaultValue("10") int anonymousAddressDaily,
        @DefaultValue("60") int anonymousGlobalHourly,
        @DefaultValue("20") int challengeDifficulty,
        @DefaultValue("3s") Duration challengeMinWait,
        @DefaultValue("30m") Duration challengeTtl,
        @DefaultValue("30") int contactRetentionDays) {
    public FeedbackProperties {
        if (challengeDifficulty < 8 || challengeDifficulty > 24) throw new IllegalArgumentException("closet.feedback.challenge-difficulty 须在 8 到 24 之间。");
        if (accountDaily < 1 || anonymousAddressHourly < 1 || anonymousAddressDaily < 1 || anonymousGlobalHourly < 1)
            throw new IllegalArgumentException("closet.feedback 的限流上限至少为 1。");
        if (challengeMinWait.isNegative() || challengeTtl.compareTo(challengeMinWait) <= 0)
            throw new IllegalArgumentException("closet.feedback.challenge-ttl 须大于 challenge-min-wait。");
        if (contactRetentionDays < 1) throw new IllegalArgumentException("closet.feedback.contact-retention-days 至少为 1。");
    }
}
