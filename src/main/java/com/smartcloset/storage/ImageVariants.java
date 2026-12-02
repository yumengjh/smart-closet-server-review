package com.smartcloset.storage;

import com.smartcloset.ClosetProperties;
import com.smartcloset.image.Images;
import com.smartcloset.image.ProcessingException;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Size;
import org.springframework.stereotype.Component;
import static org.bytedeco.opencv.global.opencv_core.*;
import static org.bytedeco.opencv.global.opencv_imgcodecs.*;
import static org.bytedeco.opencv.global.opencv_imgproc.*;

/**
 * Smaller copies of garment and processing images for lists and previews: scaled to one of a few widths and encoded
 * as WebP when the browser accepts it (PNG keeps transparency, JPEG otherwise). The original stays untouched and is
 * still what downloads, the outfit canvas and processing use.
 *
 * <p>Copies are made into a cache on the local disk, named after the original's key and version, so a rewritten
 * original gets a fresh copy and the directory can be deleted at any time. With {@code CLOSET_STORAGE_S3_VARIANTS=bucket}
 * each copy is also uploaded once, under {@code variants/}, so browsers fetch it from the bucket or its CDN instead of
 * the server. A marker beside the local file records which bucket (and prefix) holds the copy, so a copy is uploaded
 * again after a switch to another bucket. Switching modes needs no manual step: {@link #reconcile()} runs at start-up
 * and uploads every copy on this disk the bucket lacks (copies made in local mode, a cleared {@code variants/}, a new
 * bucket); switching back to local simply serves the copies still on this disk.
 */
@Component
public class ImageVariants {
    /** Requested widths snap up to one of these, so a handful of copies serve every layout. */
    static final int[] WIDTHS = {160, 320, 480, 720, 960};
    private static final int WEBP_QUALITY = 82, JPEG_QUALITY = 85;

    /**
     * created: this call made the copy (the warm-up reports how many it made). bucketKey: where the copy lives in the
     * bucket, or null when it is only on this server's disk.
     */
    public record Variant(Path file, String contentType, String etag, boolean created, String bucketKey) {}

    /** Bucket copies are content-addressed (key and version are in the name), so caches may keep them for good. */
    static final String IMMUTABLE = "public, max-age=31536000, immutable";
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ImageVariants.class);

    private final BlobStore store;
    private final Path root;
    private final boolean bucket;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    // Scaling is CPU work on the request thread; a first visit to a full wardrobe must not take every core.
    private final Semaphore encoders = new Semaphore(Math.max(1, Runtime.getRuntime().availableProcessors() / 2));

    @org.springframework.beans.factory.annotation.Autowired
    public ImageVariants(BlobStore store, ClosetProperties properties, StorageSettings settings) {
        this(store, properties.storageDir().toAbsolutePath().normalize().resolve("cache").resolve("image-variants"), settings.variantsInBucket());
    }
    /** Copies on this server's disk only. */
    public ImageVariants(BlobStore store, ClosetProperties properties) {
        this(store, properties.storageDir().toAbsolutePath().normalize().resolve("cache").resolve("image-variants"), false);
    }
    ImageVariants(BlobStore store, Path root) { this(store, root, false); }
    ImageVariants(BlobStore store, Path root, boolean bucket) { this.store = store; this.root = root; this.bucket = bucket; }

    public static int snap(int width) {
        for (int allowed : WIDTHS) if (width <= allowed) return allowed;
        return WIDTHS[WIDTHS.length - 1];
    }

    public byte[] encodePrivate(byte[] original, int width, boolean webp) {
        encoders.acquireUninterruptibly();
        try { return encode(Images.sampledForWidth(original, width).image(), width, webp ? "webp" : "jpg"); }
        finally { encoders.release(); }
    }

    /** The cached copy, created on first use; null when the original does not exist. */
    public Variant variant(String key, int width, boolean webp) throws IOException {
        String version = store.version(key);
        if (version == null) return null;
        int target = snap(width);
        String name = hash(key + "|" + version) + "-w" + target;
        String extension = webp ? "webp" : null;
        if (extension == null) {
            // Without WebP keep the original's family: transparent PNG stays PNG, everything else becomes JPEG.
            extension = BlobStore.contentType(key).equals("image/jpeg") ? "jpg" : "png";
        }
        Path file = root.resolve(name.substring(0, 2)).resolve(name + "." + extension);
        String etag = "\"" + name + "." + extension + "\"";
        String contentType = BlobStore.contentType(file.toString());
        String bucketKey = bucket ? bucketKey(name + "." + extension) : null;
        if (Files.isRegularFile(file)) return inBucket(new Variant(file, contentType, etag, false, bucketKey));
        synchronized (locks.computeIfAbsent(file.toString(), k -> new Object())) {
            try {
                if (Files.isRegularFile(file)) return inBucket(new Variant(file, contentType, etag, false, bucketKey));
                byte[] original = store.get(key);
                if (original == null) return null;
                byte[] encoded;
                encoders.acquireUninterruptibly();
                try { encoded = encode(Images.sampledForWidth(original, target).image(), target, extension); }
                finally { encoders.release(); }
                write(file, encoded);
                return inBucket(new Variant(file, contentType, etag, true, bucketKey));
            } finally { locks.remove(file.toString()); }
        }
    }

    /**
     * Where the bucket already holds this copy, or null: never scales or uploads on the calling thread, so a list can ask
     * about every row. Costs a remembered version lookup and a file check. Lists fall back to the server for the rest.
     */
    public String bucketCopy(String key, int width, boolean webp) throws IOException {
        if (!bucket) return null;
        String version = store.version(key);
        if (version == null) return null;
        String name = hash(key + "|" + version) + "-w" + snap(width);
        String extension = webp ? "webp" : BlobStore.contentType(key).equals("image/jpeg") ? "jpg" : "png";
        Path file = root.resolve(name.substring(0, 2)).resolve(name + "." + extension);
        return Files.isRegularFile(file) && uploadedHere(file) ? bucketKey(name + "." + extension) : null;
    }

    /**
     * Removes every scaled copy of an original that is about to be deleted for good (回收站彻底删除), on this disk and in
     * the bucket. Call it before deleting the original: copies are named after the original's current version. Returns
     * how many copies were removed; a copy that cannot be removed is only logged (it can no longer be reached by key).
     */
    public int forget(String key) throws IOException {
        String version = store.version(key);
        if (version == null) return 0;
        int removed = 0;
        for (int width : WIDTHS) for (String extension : new String[] {"webp", "png", "jpg"}) {
            String name = hash(key + "|" + version) + "-w" + width + "." + extension;
            Path file = root.resolve(name.substring(0, 2)).resolve(name);
            if (Files.deleteIfExists(file)) removed++;
            Files.deleteIfExists(marker(file));
            if (bucket) {
                try { store.delete(bucketKey(name)); }
                catch (IOException | RuntimeException e) { log.warn("Thumbnail {} could not be removed from the bucket: {}", bucketKey(name), e.getMessage()); }
            }
        }
        return removed;
    }

    /** Uploads the copy the first time it is needed from this bucket; on failure it is served from this server instead. */
    private Variant inBucket(Variant variant) {
        if (variant.bucketKey() == null || uploadedHere(variant.file())) return variant;
        try {
            upload(variant.file(), variant.bucketKey());
            return variant;
        } catch (IOException | RuntimeException e) {
            log.warn("Thumbnail {} stays on this server for now: {}", variant.bucketKey(), e.getMessage());
            return new Variant(variant.file(), variant.contentType(), variant.etag(), variant.created(), null);
        }
    }

    /**
     * Start-up check in bucket mode: every copy on this disk is put in the bucket unless its marker names this bucket
     * and the object is there. Covers a switch from local mode, a cleared {@code variants/} and a change of bucket or
     * prefix. One HEAD per copy, run on the low-priority warm-up thread. Returns how many copies were uploaded.
     */
    public int reconcile() {
        if (!bucket || !Files.isDirectory(root)) return 0;
        List<Path> copies;
        try (var walk = Files.walk(root, 2)) {
            copies = walk.filter(f -> Files.isRegularFile(f) && COPY.matcher(f.getFileName().toString()).matches()).toList();
        } catch (IOException e) { log.warn("Cannot list thumbnails for the bucket check: {}", e.getMessage()); return 0; }
        int uploaded = 0;
        for (Path file : copies) {
            String key = bucketKey(file.getFileName().toString());
            try {
                if (uploadedHere(file) && store.exists(key)) continue;
                upload(file, key);
                uploaded++;
            } catch (IOException | RuntimeException e) {
                log.warn("Thumbnail {} could not be uploaded now; it is served from this server until then: {}", key, e.getMessage());
            }
        }
        return uploaded;
    }

    private static final java.util.regex.Pattern COPY = java.util.regex.Pattern.compile("[0-9a-f]{32}-w\\d+\\.(webp|png|jpg)");
    private static String bucketKey(String fileName) { return "variants/" + fileName.substring(0, 2) + "/" + fileName; }
    private static Path marker(Path file) { return file.resolveSibling(file.getFileName() + ".in-bucket"); }

    /** The marker names the bucket the copy went to; a copy put in another bucket or prefix does not count. */
    private boolean uploadedHere(Path file) {
        try { return Files.readString(marker(file)).equals(store.location()); }
        catch (IOException e) { return false; }
    }

    private void upload(Path file, String key) throws IOException {
        store.put(key, Files.readAllBytes(file), BlobStore.contentType(file.toString()), IMMUTABLE);
        Files.writeString(marker(file), store.location());
    }

    static byte[] encode(BufferedImage image, int width, String extension) {
        boolean alpha = image.getColorModel().hasAlpha() && !extension.equals("jpg");
        int w = image.getWidth(), h = image.getHeight();
        int[] argb = image.getRGB(0, 0, w, h, null, 0, w);
        int channels = alpha ? 4 : 3;
        byte[] pixels = new byte[w * h * channels];
        for (int i = 0, o = 0; i < argb.length; i++) {
            int p = argb[i], a = p >>> 24;
            int r = p >> 16 & 255, g = p >> 8 & 255, b = p & 255;
            if (!alpha && a < 255) { // JPEG has no transparency: flatten onto white like the processing engines do.
                r = (r * a + 255 * (255 - a) + 127) / 255; g = (g * a + 255 * (255 - a) + 127) / 255; b = (b * a + 255 * (255 - a) + 127) / 255;
            }
            pixels[o++] = (byte) b; pixels[o++] = (byte) g; pixels[o++] = (byte) r;
            if (alpha) pixels[o++] = (byte) a;
        }
        try (Mat source = new Mat(h, w, alpha ? CV_8UC4 : CV_8UC3); Mat scaled = new Mat(); BytePointer out = new BytePointer()) {
            source.data().put(pixels);
            Mat ready = source;
            if (w > width) {
                // INTER_AREA averages the dropped pixels: no shimmering edges on knit and stripes.
                resize(source, scaled, new Size(width, Math.max(1, (int) Math.round((double) h * width / w))), 0, 0, INTER_AREA);
                ready = scaled;
            }
            int[] parameters = switch (extension) {
                case "webp" -> new int[] {IMWRITE_WEBP_QUALITY, WEBP_QUALITY};
                case "jpg" -> new int[] {IMWRITE_JPEG_QUALITY, JPEG_QUALITY, IMWRITE_JPEG_PROGRESSIVE, 1};
                default -> new int[] {IMWRITE_PNG_COMPRESSION, 6};
            };
            if (!imencode("." + extension, ready, out, new IntPointer(parameters)))
                throw new ProcessingException(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR, "VARIANT_FAILED", "缩略图生成失败。");
            byte[] bytes = new byte[(int) out.limit()];
            out.get(bytes);
            return bytes;
        }
    }

    private static void write(Path file, byte[] bytes) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = Files.createTempFile(file.getParent(), ".pending-", ".tmp");
        try {
            Files.write(tmp, bytes);
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    private static String hash(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))).substring(0, 32); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
