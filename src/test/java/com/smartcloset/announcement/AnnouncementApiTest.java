package com.smartcloset.announcement;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.smartcloset.announcement.Announcements.Placement;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * docs/design/2026-12-17-公告：投放位置、曝光与阅读统计设计.md: who sees what, when, where and how often (audience, time, slots, order,
 * the four frequencies, the daily popup limit, withdrawing, re-reminding, unseen announcements, public routes and CSRF).
 */
class AnnouncementApiTest extends AnnouncementTestBase {

    @Test void withoutAnnouncementsEverySlotIsEmpty() throws Exception {
        var s = session(account());
        var a = active(s);
        assertTrue(a.path("enabled").asBoolean());
        for (String slot : List.of("POPUP", "TOP_BAR", "TODAY_BANNER", "TRY_BANNER", "INBOX")) assertEquals(0, a.path("slots").path(slot).size(), slot);
        assertFalse(a.path("slots").has("LOGIN"));
        assertEquals(0, a.path("unread").asInt());
        assertFalse(a.path("popupToday").asBoolean());
        mvc.perform(get("/api/announcements/active")).andExpect(status().isUnauthorized());
    }

    @Test void audienceConditions() throws Exception {
        String name = account();
        var s = session(name);
        // Registration days.
        var young = publish("INFO", 0, audience("{\"type\":\"REGISTERED_DAYS\",\"min\":0,\"max\":7}"), at("TODAY_BANNER", null));
        assertEquals(young.id(), active(s).path("slots").path("TODAY_BANNER").path(0).path("id").asString());
        db.update("UPDATE closet_user SET created_at_ms=? WHERE username=?", System.currentTimeMillis() - 30 * DAY, name);
        assertEquals(0, active(s).path("slots").path("TODAY_BANNER").size());
        db.update("UPDATE closet_user SET created_at_ms=? WHERE username=?", System.currentTimeMillis() - 3 * DAY, name);
        assertEquals(1, active(s).path("slots").path("TODAY_BANNER").size());
        db.update("DELETE FROM announcement"); invalidate();

        // Platform and version.
        publish("INFO", 0, audience("{\"type\":\"PLATFORM\",\"in\":[\"PWA\",\"APP\"]}", "{\"type\":\"MIN_WEB_VERSION\",\"value\":\"1.0.40\"}"), at("TRY_BANNER", null));
        assertEquals(0, active(s, "MOBILE", "1.0.50").path("slots").path("TRY_BANNER").size());
        assertEquals(0, active(s, "PWA", "1.0.39").path("slots").path("TRY_BANNER").size());
        assertEquals(0, active(s, "PWA", null).path("slots").path("TRY_BANNER").size());
        assertEquals(1, active(s, "PWA", "1.0.40").path("slots").path("TRY_BANNER").size());
        assertEquals(1, active(s, "APP", "1.0.100").path("slots").path("TRY_BANNER").size(), "versions compare by number");
        db.update("DELETE FROM announcement"); invalidate();

        // Entitlement conditions are ignored while billing is off.
        publish("INFO", 0, audience("{\"type\":\"ENTITLED\",\"value\":true}"), at("TOP_BAR", null));
        assertEquals(1, active(s).path("slots").path("TOP_BAR").size());
        db.update("DELETE FROM announcement"); invalidate();

        // Unknown condition types are refused on save and never match on read.
        var d = draft("INFO", 0, null, at("TOP_BAR", null));
        assertEquals("ANNOUNCEMENT_AUDIENCE_INVALID", assertThrows(com.smartcloset.image.ProcessingException.class, () -> announcements.patch(d.id(),
                new Announcements.Patch(d.revision(), null, null, null, null, null, null, null, null, null, null, audience("{\"type\":\"GENDER\",\"value\":\"F\"}"), null), "t")).code());
        announcements.publish(d.id(), d.revision(), "t");
        db.update("UPDATE announcement SET audience_json=?", "{\"v\":1,\"all\":[{\"type\":\"FUTURE\"}],\"testers\":[]}"); invalidate();
        assertEquals(0, active(s).path("slots").path("TOP_BAR").size());
    }

    @Test void testersSeeATestingAnnouncementBeforeAnyoneElse() throws Exception {
        String tester = account(), other = account();
        var d = draft("INFO", 0, audience(List.of(tester)), at("TODAY_BANNER", null), at("INBOX", null));
        assertEquals("ANNOUNCEMENT_TESTERS_REQUIRED", assertThrows(com.smartcloset.image.ProcessingException.class,
                () -> announcements.test(draft("INFO", 0, null, at("INBOX", null)).id(), 1, "t")).code());
        var testing = announcements.test(d.id(), d.revision(), "t");
        assertEquals("TESTING", testing.state());
        assertEquals(1, active(session(tester)).path("slots").path("TODAY_BANNER").size());
        assertEquals(0, active(session(other)).path("slots").path("TODAY_BANNER").size());
        mvc.perform(get("/api/announcements/" + d.id()).session(session(other))).andExpect(status().isNotFound());
        mvc.perform(get("/api/announcements/" + d.id()).session(session(tester))).andExpect(status().isOk());
        announcements.publish(d.id(), testing.revision(), "t");
        assertEquals(1, active(session(other)).path("slots").path("TODAY_BANNER").size());
    }

    @Test void timeDecidesStateAndTheListKeepsEndedOnesForThirtyDays() throws Exception {
        var s = session(account());
        var a = publish(at("TODAY_BANNER", null), at("INBOX", null));
        long now = System.currentTimeMillis();
        db.update("UPDATE announcement SET starts_at_ms=?,ends_at_ms=?", now + 3_600_000L, now + 2 * DAY); invalidate();
        assertEquals("SCHEDULED", announcements.get(a.id()).state());
        assertEquals(0, active(s).path("slots").path("TODAY_BANNER").size());
        assertEquals(0, body(mvc.perform(get("/api/announcements").session(s))).path("total").asInt());

        db.update("UPDATE announcement SET starts_at_ms=?,ends_at_ms=?", now - 2 * DAY, now - 1000); invalidate();
        assertEquals("ENDED", announcements.get(a.id()).state());
        assertEquals(0, active(s).path("slots").path("TODAY_BANNER").size());
        var list = body(mvc.perform(get("/api/announcements").session(s)));
        assertEquals(1, list.path("total").asInt());
        assertTrue(list.path("items").path(0).path("ended").asBoolean());
        assertEquals("INBOX", list.path("items").path(0).path("slot").asString());
        assertEquals(0, list.path("unread").asInt(), "an ended one gives no red dot");
        mvc.perform(get("/api/announcements/" + a.id()).session(s)).andExpect(status().isOk()).andExpect(jsonPath("$.ended").value(true));

        db.update("UPDATE announcement SET ends_at_ms=?", now - 31 * DAY); invalidate();
        assertEquals(0, body(mvc.perform(get("/api/announcements").session(s))).path("total").asInt());
        mvc.perform(get("/api/announcements/" + a.id()).session(s)).andExpect(status().isNotFound());
    }

    @Test void slotSwitchesLimitsAndOrder() throws Exception {
        var s = session(account());
        var light = publish("INFO", 10, null, at("TODAY_BANNER", null));
        var heavy = publish("INFO", 50, null, at("TODAY_BANNER", null));
        var important = publish("IMPORTANT", 0, null, at("TODAY_BANNER", null));
        var today = active(s).path("slots").path("TODAY_BANNER");
        assertEquals(1, today.size(), "TODAY_BANNER shows one by default");
        assertEquals(important.id(), today.path(0).path("id").asString(), "important first");
        var slot = announcements.slots().stream().filter(x -> x.slot().equals("TODAY_BANNER")).findFirst().orElseThrow();
        announcements.updateSlot("TODAY_BANNER", new Announcements.SlotChange(slot.revision(), true, 3, "UNTIL_CLOSED", "note"));
        today = active(s).path("slots").path("TODAY_BANNER");
        assertEquals(List.of(important.id(), heavy.id(), light.id()), List.of(today.path(0).path("id").asString(), today.path(1).path("id").asString(), today.path(2).path("id").asString()));
        assertEquals("UNTIL_CLOSED", today.path(0).path("frequency").asString());
        assertEquals(3, announcements.slots().stream().filter(x -> x.slot().equals("TODAY_BANNER")).findFirst().orElseThrow().liveCount());

        var again = announcements.slots().stream().filter(x -> x.slot().equals("TODAY_BANNER")).findFirst().orElseThrow();
        announcements.updateSlot("TODAY_BANNER", new Announcements.SlotChange(again.revision(), false, 3, "UNTIL_CLOSED", null));
        assertEquals(0, active(s).path("slots").path("TODAY_BANNER").size(), "a switched-off slot shows nothing");
        assertEquals("ANNOUNCEMENT_SLOT_CONFLICT", assertThrows(com.smartcloset.image.ProcessingException.class,
                () -> announcements.updateSlot("TODAY_BANNER", new Announcements.SlotChange(again.revision(), true, 3, "UNTIL_CLOSED", null))).code());
        var popup = announcements.slots().stream().filter(x -> x.slot().equals("POPUP")).findFirst().orElseThrow();
        assertEquals("ANNOUNCEMENT_INVALID", assertThrows(com.smartcloset.image.ProcessingException.class,
                () -> announcements.updateSlot("POPUP", new Announcements.SlotChange(popup.revision(), true, 2, "ONCE", null))).code());
        announcements.updateSlot("POPUP", new Announcements.SlotChange(popup.revision(), true, popup.maxItems(), "ONCE", null));
        var inbox = announcements.slots().stream().filter(x -> x.slot().equals("INBOX")).findFirst().orElseThrow();
        announcements.updateSlot("INBOX", new Announcements.SlotChange(inbox.revision(), false, inbox.maxItems(), "EVERY_OPEN", null));
        assertEquals(0, body(mvc.perform(get("/api/announcements").session(s))).path("total").asInt(), "a switched-off inbox lists nothing");
    }

    @Test void theFourFrequencies() throws Exception {
        var s = session(account());
        var once = publish(at("TODAY_BANNER", "ONCE"));
        assertEquals(1, active(s).path("slots").path("TODAY_BANNER").size());
        send(s, "MOBILE", once, "TODAY_BANNER", "IMPRESSION");
        assertEquals(0, active(s).path("slots").path("TODAY_BANNER").size());
        db.update("DELETE FROM announcement"); invalidate();

        var daily = publish(at("TRY_BANNER", "DAILY"));
        send(s, "MOBILE", daily, "TRY_BANNER", "IMPRESSION");
        assertEquals(0, active(s).path("slots").path("TRY_BANNER").size(), "seen today");
        db.update("UPDATE announcement_receipt SET last_impression_day=?", java.sql.Date.valueOf(LocalDate.now(Announcements.ZONE).minusDays(1)));
        assertEquals(1, active(s).path("slots").path("TRY_BANNER").size(), "a new day");
        db.update("DELETE FROM announcement"); invalidate();

        var every = publish(at("TOP_BAR", "EVERY_OPEN"));
        send(s, "MOBILE", every, "TOP_BAR", "IMPRESSION");
        assertEquals(1, active(s).path("slots").path("TOP_BAR").size());
        db.update("DELETE FROM announcement"); invalidate();

        var until = publish(at("TODAY_BANNER", null));
        send(s, "MOBILE", until, "TODAY_BANNER", "IMPRESSION");
        assertEquals(1, active(s).path("slots").path("TODAY_BANNER").size(), "seen is not closed");
        send(s, "MOBILE", until, "TODAY_BANNER", "DISMISS");
        assertEquals(0, active(s).path("slots").path("TODAY_BANNER").size());
        // Receipts are per person: another account still sees it.
        assertEquals(1, active(session(account())).path("slots").path("TODAY_BANNER").size());
    }

    @Test void oneNonImportantPopupADayAndImportantOnesStillOnlyOnce() throws Exception {
        var s = session(account());
        publish("INFO", 5, null, at("POPUP", null));
        publish("INFO", 1, null, at("POPUP", null));
        var shown = active(s).path("slots").path("POPUP");
        assertEquals(1, shown.size());
        assertEquals("ONCE", shown.path(0).path("frequency").asString());
        var first = announcements.get(shown.path(0).path("id").asString());
        send(s, "MOBILE", first, "POPUP", "IMPRESSION");
        var after = active(s);
        assertTrue(after.path("popupToday").asBoolean());
        assertEquals(0, after.path("slots").path("POPUP").size(), "the second popup waits for tomorrow");

        var important = publish("IMPORTANT", 0, null, at("POPUP", "EVERY_OPEN"));
        assertEquals(important.id(), active(s).path("slots").path("POPUP").path(0).path("id").asString(), "important ignores the daily limit");
        send(s, "MOBILE", important, "POPUP", "IMPRESSION");
        assertEquals(0, active(s).path("slots").path("POPUP").size(), "and is popped once");
        db.update("UPDATE announcement_receipt SET last_impression_day=?", java.sql.Date.valueOf(LocalDate.now(Announcements.ZONE).minusDays(1)));
        assertFalse(active(s).path("popupToday").asBoolean());
        assertEquals(1, active(s).path("slots").path("POPUP").size(), "the next day brings the other popup");
    }

    @Test void theDailyLimitCountsAnnouncementsSoAnEveryOpenPopupKeepsPopping() throws Exception {
        var s = session(account());
        var everyOpen = publish("EVENT", 5, null, at("POPUP", "EVERY_OPEN"));
        var other = publish("INFO", 1, null, at("POPUP", "EVERY_OPEN"));
        assertEquals(everyOpen.id(), active(s).path("slots").path("POPUP").path(0).path("id").asString());
        send(s, "MOBILE", everyOpen, "POPUP", "IMPRESSION");
        var after = active(s);
        assertTrue(after.path("popupToday").asBoolean());
        assertEquals(everyOpen.id(), after.path("slots").path("POPUP").path(0).path("id").asString(), "the one that used today's popup keeps its own frequency");
        long now = System.currentTimeMillis();
        db.update("UPDATE announcement SET starts_at_ms=?,ends_at_ms=? WHERE id=?", now - 2 * DAY, now - 1000, everyOpen.id()); invalidate();
        assertEquals(0, active(s).path("slots").path("POPUP").size(), "another announcement still waits for tomorrow: " + other.id());
    }

    @Test void readStateWithdrawingAndRemindingAgain() throws Exception {
        var s = session(account());
        var a = publish(at("TODAY_BANNER", null), at("INBOX", null));
        var before = active(s);
        assertEquals(1, before.path("unread").asInt());
        assertFalse(before.path("slots").path("INBOX").path(0).path("read").asBoolean());
        assertTrue(before.path("slots").path("INBOX").path(0).path("frequency").isNull());
        send(s, "MOBILE", a, "TODAY_BANNER", "READ");
        var read = active(s);
        assertEquals(0, read.path("unread").asInt(), "a read in any slot counts");
        assertTrue(read.path("slots").path("INBOX").path(0).path("read").asBoolean());

        var bumped = announcements.patch(a.id(), new Announcements.Patch(announcements.get(a.id()).revision(), "新标题", null, null, null, null, null, null, null, null, null, null, true), "t");
        assertEquals(2, bumped.contentVersion());
        assertEquals(1, active(s).path("unread").asInt(), "a new content version is unread again");
        var typo = announcements.patch(a.id(), new Announcements.Patch(bumped.revision(), "改个错字", null, null, null, null, null, null, null, null, null, null, null), "t");
        assertEquals(2, typo.contentVersion(), "a plain edit keeps the version");

        var withdrawn = announcements.withdraw(a.id(), typo.revision(), false, "t");
        assertEquals("WITHDRAWN", withdrawn.state());
        assertEquals(0, active(s).path("slots").path("TODAY_BANNER").size());
        var list = body(mvc.perform(get("/api/announcements").session(s)));
        assertEquals(1, list.path("total").asInt());
        assertTrue(list.path("items").path(0).path("ended").asBoolean());
        var again = announcements.publish(a.id(), withdrawn.revision(), "t");
        assertEquals("LIVE", again.state());
        announcements.withdraw(a.id(), again.revision(), true, "t");
        assertEquals(0, body(mvc.perform(get("/api/announcements").session(s))).path("total").asInt(), "removed from the list too");
        mvc.perform(get("/api/announcements/" + a.id()).session(s)).andExpect(status().isNotFound());
        mvc.perform(get("/api/announcements/" + java.util.UUID.randomUUID()).session(s)).andExpect(status().isNotFound());
        mvc.perform(get("/api/announcements/not-an-id").session(s)).andExpect(status().isNotFound());
    }

    @Test void publicLoginNoticesPicturesAndCsrf() throws Exception {
        publish(at("TODAY_BANNER", null));
        assertEquals(0, body(mvc.perform(get("/api/announcements/public?slot=LOGIN").param("platform", "MOBILE"))).path("items").size());
        var login = publish(at("LOGIN", null), at("INBOX", null));
        var items = body(mvc.perform(get("/api/announcements/public?slot=LOGIN")).andExpect(status().isOk())).path("items");
        assertEquals(1, items.size());
        assertEquals(login.id(), items.path(0).path("id").asString());
        assertEquals("LOGIN", items.path(0).path("slot").asString());
        assertEquals("EVERY_OPEN", items.path(0).path("frequency").asString());
        assertEquals(0, body(mvc.perform(get("/api/announcements/public?slot=TODAY_BANNER"))).path("items").size());
        // A signed-in-only audience never reaches the login page.
        db.update("DELETE FROM announcement"); invalidate();
        publish("INFO", 0, audience("{\"type\":\"SIGNED_IN\",\"value\":true}"), at("LOGIN", null));
        assertEquals(0, body(mvc.perform(get("/api/announcements/public?slot=LOGIN"))).path("items").size());

        // Events: CSRF still applies; a visitor may only report the login slot.
        mvc.perform(post("/api/announcements/events").contentType("application/json").content("{\"platform\":\"MOBILE\",\"events\":[]}")).andExpect(status().isForbidden());
        report(null, "10.8.0.1", "MOBILE").andExpect(status().isNoContent());

        // Pictures: public while live or scheduled, hidden while only testing.
        var a = publish(at("TODAY_BANNER", null));
        announcements.putImage(a.id(), "image/png", png(2000, 800), "t");
        var notice = active(session(account())).path("slots").path("TODAY_BANNER").path(0);
        assertEquals("/api/announcements/" + a.id() + "/image?v=1", notice.path("imageUrl").asString());
        assertEquals("/api/announcements/" + a.id() + "/thumb?v=1", notice.path("thumbUrl").asString());
        var image = mvc.perform(get(notice.path("imageUrl").asString())).andExpect(status().isOk()).andReturn().getResponse();
        assertEquals("image/webp", image.getContentType());
        assertTrue(image.getHeader("Cache-Control").contains("max-age=86400"));
        mvc.perform(get(notice.path("thumbUrl").asString())).andExpect(status().isOk());
        var testing = draft("INFO", 0, audience(List.of("somebody")), at("TODAY_BANNER", null));
        announcements.putImage(testing.id(), "image/png", png(100, 100), "t");
        announcements.test(testing.id(), announcements.get(testing.id()).revision(), "t");
        mvc.perform(get("/api/announcements/" + testing.id() + "/image")).andExpect(status().isNotFound());
        mvc.perform(get("/api/announcements/" + a.id() + "/image").session(session(account()))).andExpect(status().isOk());
    }

    @Test void adminSessionsAndDraftsAreNeverVisibleByAccident() throws Exception {
        draft("INFO", 0, null, at("TODAY_BANNER", null));
        assertEquals(0, active(session(account())).path("slots").path("TODAY_BANNER").size(), "a draft shows nowhere");
    }
}
