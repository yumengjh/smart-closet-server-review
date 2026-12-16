package com.smartcloset.intake;

import com.smartcloset.recognition.Recognition;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;

/**
 * Picture the enhancement (G) looks at in the v2 pipeline (design 快录入柜提速与成图质量 第一期): the area of the upright, sampled
 * original where the target garment sits, as one panel. No cutout panel, no marker drawn on it. Pure functions of the picture
 * size and the 0 to 1 box, so the arithmetic is tested without images. Coordinates are relative to the upright picture (after
 * the EXIF turn), the same frame the target bounds and the user's box are given in.
 */
public final class IntakeCrop {
    /** Grow each side by this share of the box, and by at least {@link #MIN_MARGIN} of the picture's short edge. */
    static final double GROW = 0.12, MIN_MARGIN = 0.08;
    /** A crop covering less than this share of the picture is too tight (sleeves, hems): use the whole picture. */
    static final double MIN_AREA = 0.06;
    /** The crop's long edge is brought to at least {@link #MIN_LONG} and at most {@link #MAX_LONG} pixels. */
    static final int MIN_LONG = 1024, MAX_LONG = 1600;

    public record Rect(int x, int y, int width, int height) {}

    private IntakeCrop() {}

    /** The box (x, y, width, height; 0 to 1) to cut around: the model's target bounds first, else the user's BOX; null for a point or nothing. */
    public static double[] box(Recognition.Bounds bounds, QuickIntakeService.Hint hint) {
        if (bounds != null) {
            double[] box = {bounds.x(), bounds.y(), bounds.width(), bounds.height()};
            if (usable(box)) return box;
        }
        if (hint != null && "BOX".equals(hint.kind()) && hint.width() != null && hint.height() != null) {
            double[] box = {hint.x(), hint.y(), hint.width(), hint.height()};
            if (usable(box)) return box;
        }
        return null;
    }

    private static boolean usable(double[] box) {
        for (double v : box) if (!Double.isFinite(v)) return false;
        return box[2] > 0 && box[3] > 0;
    }

    /** The pixel rectangle to cut from a width x height picture; the whole picture when there is no box or the crop would be too small. */
    public static Rect region(int width, int height, double[] box) {
        var whole = new Rect(0, 0, width, height);
        if (box == null || box.length != 4 || !usable(box) || width <= 0 || height <= 0) return whole;
        double left = clamp(box[0]) * width, top = clamp(box[1]) * height;
        double right = clamp(box[0] + box[2]) * width, bottom = clamp(box[1] + box[3]) * height;
        if (right <= left || bottom <= top) return whole;
        double floor = MIN_MARGIN * Math.min(width, height);
        double mx = Math.max(GROW * (right - left), floor), my = Math.max(GROW * (bottom - top), floor);
        // The 1e-6 keeps 0.4 + 0.2 style rounding noise from adding a pixel.
        int x0 = (int) Math.max(0, Math.floor(left - mx + 1e-6)), y0 = (int) Math.max(0, Math.floor(top - my + 1e-6));
        int x1 = (int) Math.min(width, Math.ceil(right + mx - 1e-6)), y1 = (int) Math.min(height, Math.ceil(bottom + my - 1e-6));
        if ((double) (x1 - x0) * (y1 - y0) < MIN_AREA * width * height) return whole;
        return new Rect(x0, y0, x1 - x0, y1 - y0);
    }

    /** Output size of a crop: long edge at least 1024 (enlarged) and at most 1600 (reduced), aspect kept. */
    public static int[] outputSize(Rect rect) {
        int longEdge = Math.max(rect.width(), rect.height());
        double scale = longEdge < MIN_LONG ? (double) MIN_LONG / longEdge : longEdge > MAX_LONG ? (double) MAX_LONG / longEdge : 1;
        return new int[]{Math.max(1, (int) Math.round(rect.width() * scale)), Math.max(1, (int) Math.round(rect.height() * scale))};
    }

    /** The cropped picture on white, scaled to {@link #outputSize}. */
    public static BufferedImage render(BufferedImage original, Rect rect) {
        int[] size = outputSize(rect);
        var out = new BufferedImage(size[0], size[1], BufferedImage.TYPE_INT_RGB);
        var g = out.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, size[0], size[1]);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(original, 0, 0, size[0], size[1], rect.x(), rect.y(), rect.x() + rect.width(), rect.y() + rect.height(), null);
        g.dispose();
        return out;
    }

    /**
     * The recognition's target bounds read the way they agree with the local cutout. The prompt asks for bounds relative to
     * the original (panel A of the 1600x840 reference: A drawn letterboxed into 800x800 at (0, 40)), but in the 2026-12-16
     * experiment about one answer in seven gave them relative to the whole composite: right height, half the width, shifted
     * up and left. Both readings are compared with the cutout's opaque extent; the composite reading is taken only when it
     * clearly agrees better (IoU at least 0.5 and 0.2 above the given reading). Without a cutout the given bounds stand.
     */
    public static double[] reconcile(double[] given, int width, int height, double[] cutout) {
        if (given == null || cutout == null || width <= 0 || height <= 0) return given;
        double[] composite = fromComposite(given, width, height);
        if (composite == null) return given;
        double asGiven = iou(given, cutout), asComposite = iou(composite, cutout);
        return asComposite >= 0.5 && asComposite - asGiven >= 0.2 ? composite : given;
    }

    /** Bounds given relative to the whole reference composite, mapped back onto the original; null when they miss panel A. */
    static double[] fromComposite(double[] box, int width, int height) {
        double scale = Math.min(800d / width, 800d / height), w = width * scale, h = height * scale;
        double left = (800 - w) / 2, top = 40 + (800 - h) / 2;
        double x0 = clamp((box[0] * 1600 - left) / w), y0 = clamp((box[1] * 840 - top) / h);
        double x1 = clamp(((box[0] + box[2]) * 1600 - left) / w), y1 = clamp(((box[1] + box[3]) * 840 - top) / h);
        return x1 > x0 && y1 > y0 ? new double[]{x0, y0, x1 - x0, y1 - y0} : null;
    }

    /** The opaque extent of a cutout (alpha above 16) as a 0 to 1 box; null without transparency (a fallback original) or when empty. */
    public static double[] opaqueBounds(BufferedImage cutout) {
        if (cutout == null || !cutout.getColorModel().hasAlpha()) return null;
        int w = cutout.getWidth(), h = cutout.getHeight(), minX = w, minY = h, maxX = -1, maxY = -1;
        boolean clear = false;
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            if ((cutout.getRGB(x, y) >>> 24) > 16) { if (x < minX) minX = x; if (x > maxX) maxX = x; if (y < minY) minY = y; if (y > maxY) maxY = y; }
            else clear = true;
        }
        if (!clear || maxX < 0) return null;
        return new double[]{(double) minX / w, (double) minY / h, (double) (maxX + 1 - minX) / w, (double) (maxY + 1 - minY) / h};
    }

    /** The early enhancement may stand for the final one when both looked at the same box, or at boxes overlapping this much (IoU). */
    static final double AGREE = 0.6;

    /** Whether the box the early enhancement was cut from agrees with the final one: identical, or IoU at least {@link #AGREE}. */
    public static boolean agree(double[] early, double[] fin) {
        if (early == null || fin == null || early.length != 4 || fin.length != 4) return false;
        boolean same = true;
        for (int i = 0; i < 4; i++) same &= Math.abs(early[i] - fin[i]) < 1e-9;
        return same || iou(early, fin) >= AGREE;
    }

    static double iou(double[] a, double[] b) {
        double iw = Math.max(0, Math.min(a[0] + a[2], b[0] + b[2]) - Math.max(a[0], b[0]));
        double ih = Math.max(0, Math.min(a[1] + a[3], b[1] + b[3]) - Math.max(a[1], b[1]));
        double inter = iw * ih, union = a[2] * a[3] + b[2] * b[3] - inter;
        return union > 0 ? inter / union : 0;
    }

    private static double clamp(double v) { return Math.max(0, Math.min(1, v)); }
}
