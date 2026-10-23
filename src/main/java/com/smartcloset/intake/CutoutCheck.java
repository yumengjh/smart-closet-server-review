package com.smartcloset.intake;

import java.awt.image.BufferedImage;

/**
 * Local check of a background-removal result (issue #1): a light garment on a light background can come back with a
 * large part of its body half transparent (a milky "ghost") while the outline still looks plausible, and the model's
 * quality judgement may not notice. A clean cutout is opaque inside with only a thin soft edge, so the share of
 * half-transparent pixels among the visible ones is a direct, model-free signal. Pure and cheap (one pass).
 * <p>
 * Issue #78: a cutout that kept the floor, bed or wall is opaque, so the ghost signal misses it. A garment photographed
 * with a margin leaves the frame edges empty; when solid pixels run along a large part of the frame's border, or almost
 * the whole picture stayed visible, the background was not removed.
 */
public final class CutoutCheck {
    /** alpha below this is background; between it and {@link #SOLID} is half transparent. */
    static final int VISIBLE = 13, SOLID = 160;
    /** Share of half-transparent pixels among visible ones above which the cutout needs enhancement. */
    public static final double GHOST_LIMIT = 0.18;
    /** Ignore tiny results (icons, failed masks are handled elsewhere). */
    static final double MIN_VISIBLE_SHARE = 0.01;
    /** Share of the frame's border that is solid above which background is taken to remain (sleeves touching an edge stay well below). */
    public static final double BORDER_LIMIT = 0.35;
    /** Visible share above which hardly anything was removed. */
    public static final double KEPT_LIMIT = 0.9;

    public record Result(double ghostRatio, double visibleShare, double borderShare, boolean damaged, boolean residue, String reason) {
        public boolean problem() { return damaged || residue; }
    }

    private CutoutCheck() {}

    public static Result check(BufferedImage image) {
        if (image == null || !image.getColorModel().hasAlpha()) return new Result(0, 1, 0, false, false, "");
        int w = image.getWidth(), h = image.getHeight();
        // Sample at most ~250k pixels; the ratio does not need every pixel of a 4K image.
        int step = Math.max(1, (int) Math.sqrt((double) w * h / 250_000));
        long visible = 0, ghost = 0, total = 0;
        for (int y = 0; y < h; y += step) for (int x = 0; x < w; x += step) {
            int a = image.getRGB(x, y) >>> 24; total++;
            if (a >= VISIBLE) { visible++; if (a < SOLID) ghost++; }
        }
        long border = 0, solidBorder = 0;
        for (int x = 0; x < w; x += step) { border += 2; if ((image.getRGB(x, 0) >>> 24) >= SOLID) solidBorder++; if ((image.getRGB(x, h - 1) >>> 24) >= SOLID) solidBorder++; }
        for (int y = 0; y < h; y += step) { border += 2; if ((image.getRGB(0, y) >>> 24) >= SOLID) solidBorder++; if ((image.getRGB(w - 1, y) >>> 24) >= SOLID) solidBorder++; }
        double share = total == 0 ? 0 : (double) visible / total;
        double ratio = visible == 0 ? 0 : (double) ghost / visible;
        double edge = border == 0 ? 0 : (double) solidBorder / border;
        boolean damaged = share >= MIN_VISIBLE_SHARE && ratio >= GHOST_LIMIT;
        boolean residue = share >= KEPT_LIMIT || share >= MIN_VISIBLE_SHARE && edge >= BORDER_LIMIT;
        var reasons = new java.util.ArrayList<String>();
        if (damaged) reasons.add(String.format(java.util.Locale.ROOT, "本地检查：去背景结果约 %.0f%% 的衣物区域呈半透明，可能缺失或褪色，需要增强。", ratio * 100));
        if (residue) reasons.add(share >= KEPT_LIMIT
            ? String.format(java.util.Locale.ROOT, "本地检查：去背景后仍有约 %.0f%% 的画面不透明，背景基本没有去掉，需要增强。", share * 100)
            : String.format(java.util.Locale.ROOT, "本地检查：去背景结果沿画面边缘约 %.0f%% 不透明，可能残留地面、床单或墙面，需要增强。", edge * 100));
        return new Result(Math.round(ratio * 1000) / 1000.0, Math.round(share * 1000) / 1000.0, Math.round(edge * 1000) / 1000.0, damaged, residue, String.join("", reasons));
    }
}
