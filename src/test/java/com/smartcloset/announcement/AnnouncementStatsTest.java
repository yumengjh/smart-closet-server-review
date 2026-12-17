package com.smartcloset.announcement;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Design 2026-12-17 section 5: what counts and what does not. 30 minute impression de-duplication, one read and one dismiss a day, a click
 * ceiling, head counts per account across platforms, per day per slot users, administrators and testing never counted, visitors counted
 * without people and limited per address, unfit reports dropped, receipts cleaned after the retention period.
 */
class AnnouncementStatsTest extends AnnouncementTestBase {

    private long sum(String column, String id) {
        return db.queryForObject("SELECT COALESCE(SUM(" + column + "),0) FROM announcement_stat_day WHERE announcement_id=?", Long.class, id);
    }

    @Test void impressionsCountOncePerThirtyMinutesAndUsersOncePerDayAndSlot() throws Exception {
        var s = session(account());
        var a = publish(at("TODAY_BANNER", "EVERY_OPEN"));
        send(s, "MOBILE", a, "TODAY_BANNER", "IMPRESSION");
        send(s, "MOBILE", a, "TODAY_BANNER", "IMPRESSION");
        assertEquals(1, sum("impressions", a.id()), "the second one inside half an hour is dropped");
        db.update("UPDATE announcement_receipt SET last_impression_at_ms=last_impression_at_ms-3600000");
        send(s, "MOBILE", a, "TODAY_BANNER", "IMPRESSION");
        assertEquals(2, sum("impressions", a.id()));
        assertEquals(1, sum("impression_users", a.id()), "one person, one day, one slot");
        assertEquals(2, db.queryForObject("SELECT impressions FROM announcement_receipt WHERE announcement_id=?", Integer.class, a.id()));
    }

    @Test void readsAndDismissesOncePerDayClicksUpToTheCeiling() throws Exception {
        var s = session(account());
        var a = publish(at("TODAY_BANNER", null));
        for (int i = 0; i < 3; i++) { send(s, "MOBILE", a, "TODAY_BANNER", "READ"); send(s, "MOBILE", a, "TODAY_BANNER", "DISMISS"); }
        assertEquals(1, sum("reads", a.id()));
        assertEquals(1, sum("dismisses", a.id()));
        db.update("UPDATE announcement_receipt SET read_at_ms=read_at_ms-2*86400000, dismissed_at_ms=dismissed_at_ms-2*86400000");
        send(s, "MOBILE", a, "TODAY_BANNER", "READ"); send(s, "MOBILE", a, "TODAY_BANNER", "DISMISS");
        assertEquals(2, sum("reads", a.id()), "a new day counts again");
        assertEquals(2, sum("dismisses", a.id()));
        String click = event(a, "TODAY_BANNER", "CLICK");
        for (int i = 0; i < 2; i++) report(s, null, "MOBILE", java.util.Collections.nCopies(15, click).toArray(new String[0])).andExpect(status().isNoContent());
        assertEquals(20, sum("clicks", a.id()), "at most 20 clicks a day per person");
        assertEquals(1, sum("click_users", a.id()));
    }

    @Test void headCountsFollowAccountsNotDevicesAndSlotsAddUp() throws Exception {
        var one = session(account()); var two = session(account());
        var a = publish(at("TODAY_BANNER", null), at("TOP_BAR", null), at("INBOX", null));
        send(one, "MOBILE", a, "TODAY_BANNER", "IMPRESSION");
        send(one, "DESKTOP", a, "TOP_BAR", "IMPRESSION");
        send(one, "DESKTOP", a, "TODAY_BANNER", "READ");
        send(two, "PWA", a, "TODAY_BANNER", "IMPRESSION");
        send(two, "PWA", a, "TODAY_BANNER", "CLICK");
        var view = stats.stats(a.id(), null, null, null);
        assertEquals(3, view.totals().impressions());
        assertEquals(2, view.totals().impressionUsers(), "two people on three devices and slots");
        assertEquals(1, view.totals().readUsers());
        assertEquals(1, view.totals().clickUsers());
        assertEquals(0.5, view.totals().readRate());
        assertEquals(0.5, view.totals().clickRate());
        var slots = view.slots();
        assertEquals(List.of("TOP_BAR", "TODAY_BANNER"), slots.stream().map(AnnouncementStats.SlotStat::slot).toList());
        assertEquals(3, slots.stream().mapToLong(AnnouncementStats.SlotStat::impressionUsers).sum(), "slot users are per day per slot sums");
        assertEquals(Set_of("MOBILE", "DESKTOP", "PWA"), view.platforms().stream().map(AnnouncementStats.PlatformStat::platform).collect(java.util.stream.Collectors.toSet()));
        assertEquals(LocalDate.now(Announcements.ZONE).toString(), view.daily().getLast().day());
        assertEquals(1, view.versions().size());
        var list = announcements.list(new Announcements.Query("LIVE", null, null, null, 1, 20));
        assertEquals(2, list.items().getFirst().stats().impressionUsers());
        assertEquals(1, list.counts().get("LIVE"));
    }
    private static java.util.Set<String> Set_of(String... v) { return java.util.Set.of(v); }

    @Test void administratorsAndTestingNeverCount() throws Exception {
        String admin = account(), tester = account();
        var live = publish(at("TODAY_BANNER", null));
        send(session(admin, "ADMIN"), "MOBILE", live, "TODAY_BANNER", "IMPRESSION");
        assertEquals(0, sum("impressions", live.id()));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM announcement_receipt WHERE announcement_id=? AND counted=FALSE", Integer.class, live.id()), "frequency still works for admins");

        var d = draft("INFO", 0, audience(List.of(tester)), at("TODAY_BANNER", null), at("INBOX", null));
        var testing = announcements.test(d.id(), d.revision(), "t");
        send(session(tester), "MOBILE", testing, "TODAY_BANNER", "IMPRESSION");
        send(session(tester), "MOBILE", testing, "TODAY_BANNER", "READ");
        assertEquals(0, sum("impressions", d.id()));
        assertEquals(0, sum("reads", d.id()));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM announcement_receipt WHERE announcement_id=?", Integer.class, d.id()));
        announcements.publish(d.id(), testing.revision(), "t");
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM announcement_receipt WHERE announcement_id=?", Integer.class, d.id()), "test receipts are dropped at publishing");
        send(session(tester), "MOBILE", announcements.get(d.id()), "TODAY_BANNER", "IMPRESSION");
        assertEquals(1, sum("impressions", d.id()));
    }

    @Test void visitorsCountWithoutPeopleAndAreLimitedPerAddress() throws Exception {
        var login = publish(at("LOGIN", null));
        var banner = publish(at("TODAY_BANNER", null));
        report(null, "10.7.0.1", "MOBILE", event(login, "LOGIN", "IMPRESSION"), event(login, "LOGIN", "IMPRESSION"), event(login, "LOGIN", "CLICK"),
                event(banner, "TODAY_BANNER", "IMPRESSION")).andExpect(status().isNoContent());
        var view = stats.stats(login.id(), null, null, null);
        assertEquals(2, view.totals().anonymousImpressions(), "no 30 minute rule without a person");
        assertEquals(1, view.totals().anonymousClicks());
        assertEquals(0, view.totals().impressionUsers());
        assertNull(view.totals().readRate());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM announcement_receipt", Integer.class));
        assertEquals(0, sum("impressions", banner.id()), "a visitor cannot report any other slot");

        String line = event(login, "LOGIN", "IMPRESSION");
        for (int i = 0; i < 4; i++) report(null, "10.7.0.2", "MOBILE", java.util.Collections.nCopies(20, line).toArray(new String[0])).andExpect(status().isNoContent());
        assertEquals(2 + 60, sum("impressions", login.id()) , "sixty events an hour per address digest (the first address is another bucket)");
    }

    @Test void unfitReportsAreDroppedQuietly() throws Exception {
        var s = session(account());
        var a = publish(at("TODAY_BANNER", null));
        var other = publish(at("TOP_BAR", null));
        report(s, null, "MOBILE", "{\"id\":\"" + a.id() + "\",\"contentVersion\":9,\"slot\":\"TODAY_BANNER\",\"type\":\"IMPRESSION\"}",
                "{\"id\":\"" + java.util.UUID.randomUUID() + "\",\"contentVersion\":1,\"slot\":\"TODAY_BANNER\",\"type\":\"IMPRESSION\"}",
                event(a, "TOP_BAR", "IMPRESSION"), event(a, "NOWHERE", "IMPRESSION"), event(a, "TODAY_BANNER", "SHARE"), "{\"id\":1}", "null",
                event(other, "TOP_BAR", "IMPRESSION")).andExpect(status().isNoContent());
        assertEquals(0, sum("impressions", a.id()));
        assertEquals(1, sum("impressions", other.id()), "only the fitting one counted");
        db.update("UPDATE announcement_slot SET enabled=FALSE WHERE slot_key='TODAY_BANNER'"); invalidate();
        send(s, "MOBILE", a, "TODAY_BANNER", "IMPRESSION");
        assertEquals(0, sum("impressions", a.id()), "a switched-off slot takes no reports");
        report(s, null, "MOBILE", "oops").andExpect(status().isBadRequest());
    }

    @Test void receiptsGoOneHundredEightyDaysAfterTheEndButTheNumbersStay() throws Exception {
        var s = session(account());
        var a = publish(at("TODAY_BANNER", null));
        send(s, "MOBILE", a, "TODAY_BANNER", "IMPRESSION");
        long now = System.currentTimeMillis();
        db.update("UPDATE announcement SET starts_at_ms=?,ends_at_ms=?", now - 200 * DAY, now - 100 * DAY); invalidate();
        assertEquals(0, events.sweep(now));
        db.update("UPDATE announcement SET ends_at_ms=?", now - 181 * DAY); invalidate();
        assertEquals(1, events.sweep(now));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM announcement_receipt", Integer.class));
        assertEquals(1, sum("impressions", a.id()));
        announcements.delete(a.id());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM announcement_stat_day", Integer.class), "deleting cascades to the numbers");
    }

    @Test void statsFollowTheContentVersionAndRejectBadRanges() throws Exception {
        var s = session(account());
        var a = publish(at("TODAY_BANNER", "EVERY_OPEN"));
        send(s, "MOBILE", a, "TODAY_BANNER", "IMPRESSION");
        var bumped = announcements.patch(a.id(), new Announcements.Patch(announcements.get(a.id()).revision(), null, null, null, null, null, null, null, null, null, null, null, true), "t");
        send(s, "MOBILE", bumped, "TODAY_BANNER", "IMPRESSION");
        send(s, "MOBILE", bumped, "TODAY_BANNER", "IMPRESSION");
        assertEquals(List.of(1, 2), stats.stats(a.id(), null, null, null).versions());
        assertEquals(1, stats.stats(a.id(), 1, null, null).totals().impressions());
        assertEquals(1, stats.stats(a.id(), 2, null, null).totals().impressions(), "versions are counted apart");
        assertEquals(2, stats.stats(a.id(), 2, null, null).contentVersion());
        assertEquals("ANNOUNCEMENT_INVALID", assertThrows(com.smartcloset.image.ProcessingException.class,
                () -> stats.stats(a.id(), null, LocalDate.now().minusDays(400), LocalDate.now())).code());
        assertEquals("ANNOUNCEMENT_INVALID", assertThrows(com.smartcloset.image.ProcessingException.class,
                () -> stats.stats(a.id(), null, LocalDate.now(), LocalDate.now().minusDays(1))).code());
        assertEquals("ANNOUNCEMENT_NOT_FOUND", assertThrows(com.smartcloset.image.ProcessingException.class,
                () -> stats.stats(java.util.UUID.randomUUID().toString(), null, null, null)).code());
    }
}
