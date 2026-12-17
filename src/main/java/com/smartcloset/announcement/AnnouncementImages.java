package com.smartcloset.announcement;

import com.drew.imaging.ImageMetadataReader;
import com.drew.metadata.webp.WebpDirectory;
import com.smartcloset.image.ProcessingException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Size;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import static org.bytedeco.opencv.global.opencv_core.CV_8UC1;
import static org.bytedeco.opencv.global.opencv_imgcodecs.*;
import static org.bytedeco.opencv.global.opencv_imgproc.*;

/**
 * Announcement picture (design 3): jpg, png or webp up to 2 MB, decoded and re-encoded as webp so no EXIF or other metadata survives,
 * long side at most 1280, plus a 480 thumbnail. Pure image work, no storage and no database.
 */
@Component
public class AnnouncementImages {
    public static final int MAX_BYTES = 2 * 1024 * 1024, FULL_SIDE = 1280, THUMB_SIDE = 480, WEBP_QUALITY = 82;
    private static final long MAX_PIXELS = 36_000_000L;
    public static final String TYPE = "image/webp";

    public record Encoded(byte[] full, byte[] thumb) {}

    public Encoded encode(String type, byte[] input) {
        if (input == null || input.length == 0) throw format();
        if (input.length > MAX_BYTES) throw new ProcessingException(HttpStatus.PAYLOAD_TOO_LARGE, "ANNOUNCEMENT_IMAGE_TOO_LARGE", "配图不能超过 2 MB。");
        String mime = type == null ? "" : type.split(";")[0].strip().toLowerCase(java.util.Locale.ROOT);
        validateFormat(mime, input);
        checkDimensions(input, mime);
        try (var raw = new Mat(1, input.length, CV_8UC1)) {
            raw.data().put(input);
            // IMREAD_COLOR applies the EXIF orientation and drops transparency; the re-encoded file carries no metadata at all.
            try (var source = imdecode(raw, IMREAD_COLOR)) {
                if (source.empty()) throw format();
                return new Encoded(scaled(source, FULL_SIDE), scaled(source, THUMB_SIDE));
            }
        }
    }

    private static byte[] scaled(Mat source, int side) {
        int w = source.cols(), h = source.rows();
        double ratio = Math.min(1.0, (double) side / Math.max(w, h));
        try (var reduced = new Mat(); var output = new BytePointer(); var params = new IntPointer(IMWRITE_WEBP_QUALITY, WEBP_QUALITY)) {
            Mat target = source;
            if (ratio < 1) {
                try (var size = new Size(Math.max(1, (int) Math.round(w * ratio)), Math.max(1, (int) Math.round(h * ratio)))) {
                    resize(source, reduced, size, 0, 0, INTER_AREA);
                }
                target = reduced;
            }
            if (!imencode(".webp", target, output, params)) throw new ProcessingException(HttpStatus.INTERNAL_SERVER_ERROR, "ANNOUNCEMENT_IMAGE_FAILED", "配图处理失败。");
            byte[] bytes = new byte[Math.toIntExact(output.limit())];
            output.get(bytes);
            return bytes;
        }
    }

    private static ProcessingException format() {
        return new ProcessingException(HttpStatus.BAD_REQUEST, "ANNOUNCEMENT_IMAGE_INVALID", "请选择有效的 JPG、PNG 或 WebP 图片。");
    }

    private static void validateFormat(String type, byte[] bytes) {
        if (bytes.length < 12) throw format();
        boolean png = bytes[0] == (byte) 137 && bytes[1] == 80 && bytes[2] == 78 && bytes[3] == 71;
        boolean jpeg = bytes[0] == (byte) 255 && bytes[1] == (byte) 216 && bytes[2] == (byte) 255;
        boolean webp = new String(bytes, 0, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("RIFF")
                && new String(bytes, 8, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("WEBP");
        if (!(png && type.equals("image/png") || jpeg && type.equals("image/jpeg") || webp && type.equals("image/webp"))) throw format();
    }

    private static void checkDimensions(byte[] bytes, String type) {
        int width, height;
        try {
            if ("image/webp".equals(type)) {
                var webp = ImageMetadataReader.readMetadata(new ByteArrayInputStream(bytes)).getFirstDirectoryOfType(WebpDirectory.class);
                if (webp == null) throw format();
                width = webp.getInt(WebpDirectory.TAG_IMAGE_WIDTH);
                height = webp.getInt(WebpDirectory.TAG_IMAGE_HEIGHT);
            } else {
                try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
                    var readers = ImageIO.getImageReaders(input);
                    if (!readers.hasNext()) throw format();
                    ImageReader reader = readers.next();
                    try {
                        reader.setInput(input, true, true);
                        width = reader.getWidth(0);
                        height = reader.getHeight(0);
                    } finally { reader.dispose(); }
                }
            }
        } catch (IOException | com.drew.imaging.ImageProcessingException | com.drew.metadata.MetadataException e) { throw format(); }
        if (width < 1 || height < 1 || (long) width * height > MAX_PIXELS)
            throw new ProcessingException(HttpStatus.BAD_REQUEST, "ANNOUNCEMENT_IMAGE_INVALID", "配图不能超过 3600 万像素。");
    }
}
