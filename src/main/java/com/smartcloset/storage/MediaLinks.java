package com.smartcloset.storage;

import java.io.IOException;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Direct bucket or CDN links for images that a response lists by the dozen (management pages: preset library, source
 * garments, creation trials and previews), design 2026-11-28 后台出图与存储桶 §3. With images in a bucket and
 * {@code serve=redirect}, the browser fetches them from the bucket instead of through the management gateway and this
 * server. On local storage, in proxy mode, or before a list copy exists, the link is empty and callers keep their
 * server route. Asking never scales or uploads on the request thread: a missing copy is made in the background, so the
 * next visit gets it.
 */
@Component
public class MediaLinks {
    private static final Logger log = LoggerFactory.getLogger(MediaLinks.class);
    private final BlobStore store;
    private final StorageSettings settings;
    private final ImageVariants variants;
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor maker = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(2000), r -> {
        var thread = new Thread(r, "media-link-copies");
        thread.setDaemon(true); thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    }, new ThreadPoolExecutor.DiscardPolicy());

    public MediaLinks(BlobStore store, StorageSettings settings, ImageVariants variants) {
        this.store = store; this.settings = settings; this.variants = variants;
        maker.allowCoreThreadTimeOut(true);
    }

    /** True when images can be linked directly at all. */
    public boolean direct() { return settings.s3() && settings.redirect() && !(store instanceof LocalBlobStore); }

    /** A list copy at most {@code width} wide, from the bucket or its CDN. */
    public Optional<String> thumbnail(String key, int width) {
        if (!direct() || key == null) return Optional.empty();
        try {
            String copy = variants.bucketCopy(key, width, true);
            if (copy != null) return store.sharedLink(copy, settings.urlWindow()).map(l -> l.uri().toString());
            if (settings.variantsInBucket()) prepare(key, width);
        } catch (IOException | RuntimeException e) {
            log.debug("No direct thumbnail for {}: {}", key, e.getMessage());
        }
        return Optional.empty();
    }

    /** Thumbnails for a page of rows, looked up in parallel (each may cost one remembered HEAD). Keys may repeat or be null. */
    public Map<String, String> thumbnails(Collection<String> keys, int width) {
        var result = new ConcurrentHashMap<String, String>();
        if (!direct()) return result;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String key : new java.util.HashSet<>(keys))
                if (key != null) pool.submit(() -> thumbnail(key, width).ifPresent(url -> result.put(key, url)));
        }
        return result;
    }

    /** The full image (a trial result opened large), from the bucket or its CDN. */
    public Optional<String> original(String key) {
        if (!direct() || key == null) return Optional.empty();
        return store.sharedLink(key, settings.urlWindow()).map(l -> l.uri().toString());
    }

    /** A short presigned link, never through the CDN: operator-uploaded portraits. */
    public Optional<String> personal(String key) {
        if (!direct() || key == null) return Optional.empty();
        return store.link(key, StorageSettings.PRIVATE_WINDOW).map(l -> l.uri().toString());
    }

    private void prepare(String key, int width) {
        String id = key + "|" + ImageVariants.snap(width);
        if (!queued.add(id)) return;
        maker.execute(() -> {
            try { variants.variant(key, width, true); }
            catch (IOException | RuntimeException e) { log.debug("List copy of {} not made: {}", key, e.getMessage()); }
            finally { queued.remove(id); }
        });
    }
}
