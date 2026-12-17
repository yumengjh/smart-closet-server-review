package com.smartcloset.announcement;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Hourly clean-up of old receipts (design 6, 9.4) on its own scheduler thread, never {@code @Scheduled} (#233). */
@Component
public class AnnouncementJanitor {
    private static final Logger log = LoggerFactory.getLogger(AnnouncementJanitor.class);
    private final AnnouncementEvents events;
    private ScheduledExecutorService executor;

    public AnnouncementJanitor(AnnouncementEvents events) { this.events = events; }

    @PostConstruct void start() {
        executor = Executors.newSingleThreadScheduledExecutor(r -> { var t = new Thread(r, "announcement-janitor"); t.setDaemon(true); return t; });
        executor.scheduleWithFixedDelay(() -> {
            try { events.sweep(System.currentTimeMillis()); } catch (RuntimeException e) { log.warn("announcement clean-up failed: {}", e.getClass().getSimpleName()); }
        }, 2, 60, TimeUnit.MINUTES);
    }

    @PreDestroy void stop() { if (executor != null) executor.shutdownNow(); }
}
