package com.smartcloset.announcement;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.security.ClosetIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * End-user announcement routes (design 7). Everything answers 404 while {@code closet.announcement.enabled} is off. The public list for
 * the login page, the pictures and the event report are open to signed-out visitors (SecurityConfiguration); the report still needs
 * the CSRF token and only accepts the login slot without a session. Nothing here logs titles, texts, addresses or agents.
 */
@RestController
@RequestMapping("/api/announcements")
class AnnouncementController {
    static final int MAX_REQUEST_BYTES = 4 * 1024;
    private final AnnouncementDelivery delivery;
    private final AnnouncementEvents events;
    private final Announcements announcements;
    private final ObjectMapper json;

    AnnouncementController(AnnouncementDelivery delivery, AnnouncementEvents events, Announcements announcements, ObjectMapper json) {
        this.delivery = delivery; this.events = events; this.announcements = announcements; this.json = json;
    }

    @GetMapping("/active")
    AnnouncementDelivery.Active active(@RequestParam(required = false) String platform, @RequestParam(required = false) String webVersion) {
        return delivery.active(signedIn(), platform, webVersion);
    }

    @GetMapping("/public")
    AnnouncementDelivery.PublicNotices publicNotices(@RequestParam(defaultValue = "LOGIN") String slot, @RequestParam(required = false) String platform,
                                                      @RequestParam(required = false) String webVersion) {
        return delivery.publicNotices(slot, platform, webVersion);
    }

    @GetMapping
    AnnouncementDelivery.InboxPage list(@RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size,
                                        @RequestParam(required = false) String platform, @RequestParam(required = false) String webVersion) {
        return delivery.inboxPage(signedIn(), platform, webVersion, page, size);
    }

    @GetMapping("/{id}")
    AnnouncementDelivery.InboxNotice detail(@PathVariable String id, @RequestParam(required = false) String platform, @RequestParam(required = false) String webVersion) {
        return delivery.detail(signedIn(), platform, webVersion, id);
    }

    @PostMapping(value = "/events", consumes = "application/json")
    ResponseEntity<Void> report(HttpServletRequest request) throws IOException {
        delivery.requireEnabled();
        byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) throw new ProcessingException(HttpStatus.PAYLOAD_TOO_LARGE, "ANNOUNCEMENT_EVENTS_TOO_LARGE", "上报内容太长了。");
        AnnouncementEvents.Batch batch;
        try { batch = json.readValue(body, AnnouncementEvents.Batch.class); }
        catch (JacksonException e) { throw new ProcessingException(HttpStatus.BAD_REQUEST, "ANNOUNCEMENT_EVENTS_INVALID", "上报内容不正确。"); }
        events.record(batch, ClosetIdentity.accountUsername(), ClosetIdentity.administrator(), request.getRemoteAddr());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/image")
    ResponseEntity<byte[]> image(@PathVariable String id, @RequestParam(name = "v", required = false) String version) throws IOException { return picture(id, false); }

    @GetMapping("/{id}/thumb")
    ResponseEntity<byte[]> thumb(@PathVariable String id, @RequestParam(name = "v", required = false) String version) throws IOException { return picture(id, true); }

    private ResponseEntity<byte[]> picture(String id, boolean thumb) throws IOException {
        delivery.requireEnabled();
        var row = announcements.snapshot().rows().stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
        long now = announcements.now();
        if (row == null || !delivery.pictureVisible(row, ClosetIdentity.accountUsername(), now)) throw missing();
        var preview = announcements.picture(row, thumb);
        if (preview == null) throw missing();
        boolean open = row.live(now) || "PUBLISHED".equals(row.publishState()) && now < row.startsAtMs();
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(preview.contentType()))
                .cacheControl(open ? CacheControl.maxAge(Duration.ofDays(1)).cachePublic() : CacheControl.maxAge(Duration.ofHours(1)).cachePrivate()).body(preview.bytes());
    }

    private static String signedIn() {
        String username = ClosetIdentity.accountUsername();
        if (username == null) throw new ProcessingException(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_REQUIRED", "登录已失效，请重新登录。");
        return username;
    }

    private static ProcessingException missing() { return new ProcessingException(HttpStatus.NOT_FOUND, "ANNOUNCEMENT_NOT_FOUND", "没有找到这条公告。"); }

    @Configuration
    @EnableConfigurationProperties(AnnouncementProperties.class)
    static class Settings {}
}
