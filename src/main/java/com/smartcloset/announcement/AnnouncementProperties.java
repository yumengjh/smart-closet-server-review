package com.smartcloset.announcement;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code closet.announcement.*} (docs/design/2026-12-17-公告：投放位置、曝光与阅读统计设计.md 9.4). */
@ConfigurationProperties("closet.announcement")
public record AnnouncementProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("1") int popupDailyLimit,
        @DefaultValue("90") int maxDurationDays,
        @DefaultValue("30") int inboxKeepDays,
        @DefaultValue("180") int receiptRetentionDays,
        @DefaultValue("60") int anonymousEventsHourly) {
    public AnnouncementProperties {
        if (popupDailyLimit < 1) throw new IllegalArgumentException("closet.announcement.popup-daily-limit 至少为 1。");
        if (maxDurationDays < 1 || maxDurationDays > 365) throw new IllegalArgumentException("closet.announcement.max-duration-days 须在 1 到 365 之间。");
        if (inboxKeepDays < 0) throw new IllegalArgumentException("closet.announcement.inbox-keep-days 不能为负。");
        if (receiptRetentionDays < 1) throw new IllegalArgumentException("closet.announcement.receipt-retention-days 至少为 1。");
        if (anonymousEventsHourly < 1) throw new IllegalArgumentException("closet.announcement.anonymous-events-hourly 至少为 1。");
    }
}
