package com.smartcloset.announcement;

/** Public helpers for tests outside this package. */
public final class AnnouncementTestSupport {
    private AnnouncementTestSupport() {}
    public static byte[] png(int w, int h) throws Exception {
        var image = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", out);
        return out.toByteArray();
    }
}
