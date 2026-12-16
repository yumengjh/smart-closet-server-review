package com.smartcloset.intake;

import com.smartcloset.recognition.Recognition;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Issue #313: where the v2 enhancement looks. Pure arithmetic on the upright (EXIF-turned) picture's size. */
class IntakeCropTest {
    private static IntakeCrop.Rect whole(int w, int h) { return new IntakeCrop.Rect(0, 0, w, h); }

    @Test void growsTheBoxByTwelvePercentOrAtLeastEightPercentOfTheShortEdge() {
        // 1000x1000, box 400..600: 12% of 200 is 24 but the floor is 80 pixels per side.
        assertEquals(new IntakeCrop.Rect(320, 320, 360, 360), IntakeCrop.region(1000, 1000, new double[]{.4, .4, .2, .2}), "short-edge floor wins for a small box");
        // box 100..900 wide: 12% of 800 is 96 > 80.
        assertEquals(new IntakeCrop.Rect(4, 220, 992, 560), IntakeCrop.region(1000, 1000, new double[]{.1, .3, .8, .4}));
    }

    @Test void coordinatesBelongToTheUprightPictureSoAPortraitFromARotatedPhotoIsCutOnItsOwnAxes() {
        // A phone photo stored 1600x900 and turned by EXIF is 900x1600 upright; the box is read on those axes.
        var rect = IntakeCrop.region(900, 1600, new double[]{.25, .5, .5, .25});
        assertEquals(new IntakeCrop.Rect(153, 728, 594, 544), rect);
    }

    @Test void aBoxPastTheEdgeIsCutAtTheEdge() {
        var rect = IntakeCrop.region(1000, 800, new double[]{.7, .6, .6, .6});
        assertEquals(1000, rect.x() + rect.width());
        assertEquals(800, rect.y() + rect.height());
        assertTrue(rect.x() >= 0 && rect.y() >= 0);
        assertEquals(whole(1000, 800), IntakeCrop.region(1000, 800, new double[]{-.5, -.5, 2, 2}));
    }

    @Test void aCropUnderSixPercentOfThePictureFallsBackToTheWholePicture() {
        assertEquals(whole(4000, 4000), IntakeCrop.region(4000, 4000, new double[]{.5, .5, .01, .01}), "40 px plus the 8% floor on each side is still under 6% of a 4000 px square");
    }

    @Test void noBoxMeansTheWholePicture() {
        assertEquals(whole(640, 480), IntakeCrop.region(640, 480, null));
        assertEquals(whole(640, 480), IntakeCrop.region(640, 480, new double[]{Double.NaN, 0, 1, 1}));
        assertNull(IntakeCrop.box(null, new QuickIntakeService.Hint("POINT", .5, .5, null, null)), "a point only chooses");
        assertNull(IntakeCrop.box(null, null));
    }

    @Test void modelBoundsComeFirstThenTheUsersBox() {
        var bounds = new Recognition.Bounds(.1, .2, .3, .4);
        var hint = new QuickIntakeService.Hint("BOX", .5, .5, .2, .2);
        assertArrayEquals(new double[]{.1, .2, .3, .4}, IntakeCrop.box(bounds, hint));
        assertArrayEquals(new double[]{.5, .5, .2, .2}, IntakeCrop.box(null, hint));
        assertArrayEquals(new double[]{.5, .5, .2, .2}, IntakeCrop.box(new Recognition.Bounds(.1, .1, 0, .3), hint), "unusable bounds are ignored");
    }

    @Test void theCropIsBroughtToALongEdgeBetween1024And1600() {
        assertArrayEquals(new int[]{728, 1024}, IntakeCrop.outputSize(new IntakeCrop.Rect(0, 0, 54, 76)));
        assertArrayEquals(new int[]{1200, 900}, IntakeCrop.outputSize(new IntakeCrop.Rect(0, 0, 1200, 900)), "already in range");
        assertArrayEquals(new int[]{1600, 800}, IntakeCrop.outputSize(new IntakeCrop.Rect(0, 0, 3200, 1600)));
    }

    /** The A-panel box of a width x height original written in the frame of the whole 1600x840 reference composite. */
    private static double[] inComposite(double[] a, int width, int height) {
        double scale = Math.min(800d / width, 800d / height), w = width * scale, h = height * scale, left = (800 - w) / 2, top = 40 + (800 - h) / 2;
        return new double[]{(left + a[0] * w) / 1600, (top + a[1] * h) / 840, a[2] * w / 1600, a[3] * h / 840};
    }

    @Test void boundsGivenInTheCompositeFrameAreMappedBackOntoTheOriginal() {
        double[] truth = {.1, .05, .8, .9};
        double[] back = IntakeCrop.fromComposite(inComposite(truth, 400, 800), 400, 800);
        assertArrayEquals(truth, back, 1e-9);
        assertNull(IntakeCrop.fromComposite(new double[]{.6, .1, .3, .5}, 400, 800), "a box on panel B is not on the original");
    }

    @Test void reconcileTakesTheCompositeReadingOnlyWhenTheCutoutClearlyAgreesWithIt() {
        double[] garment = {.1, .05, .8, .9};
        double[] misread = inComposite(garment, 400, 800);
        assertArrayEquals(garment, IntakeCrop.reconcile(misread, 400, 800, new double[]{.12, .06, .76, .88}), 1e-9, "half-width composite answer is mapped back");
        assertArrayEquals(garment, IntakeCrop.reconcile(garment, 400, 800, new double[]{.12, .06, .76, .88}), "a correct answer stays");
        assertArrayEquals(misread, IntakeCrop.reconcile(misread, 400, 800, null), "without a cutout nothing is guessed");
        double[] small = {.4, .4, .2, .2};
        assertArrayEquals(small, IntakeCrop.reconcile(small, 1000, 1000, new double[]{0, 0, 1, 1}), "neither reading fits: keep the given one");
    }

    @Test void opaqueBoundsReadTheCutoutAndIgnoreAnOpaqueFallback() {
        var cut = new java.awt.image.BufferedImage(100, 200, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        var g = cut.createGraphics(); g.setColor(java.awt.Color.BLUE); g.fillRect(10, 20, 50, 100); g.dispose();
        assertArrayEquals(new double[]{.1, .1, .5, .5}, IntakeCrop.opaqueBounds(cut), 1e-9);
        assertNull(IntakeCrop.opaqueBounds(new java.awt.image.BufferedImage(10, 10, java.awt.image.BufferedImage.TYPE_INT_RGB)), "no alpha: the original was used");
        assertNull(IntakeCrop.opaqueBounds(new java.awt.image.BufferedImage(10, 10, java.awt.image.BufferedImage.TYPE_INT_ARGB)), "fully clear");
    }

    @Test void anEarlyEnhancementStandsForTheFinalOneOnlyWhenBothLookedAtTheSameBox() {
        double[] box = {.2, .2, .5, .6};
        assertTrue(IntakeCrop.agree(box, new double[]{.2, .2, .5, .6}), "the same user box");
        assertTrue(IntakeCrop.agree(box, new double[]{.22, .2, .5, .6}), "a slightly shifted box");
        assertFalse(IntakeCrop.agree(box, new double[]{.6, 0, .3, .3}), "another place");
        assertFalse(IntakeCrop.agree(box, new double[]{.2, .2, .2, .2}), "a much smaller box inside it: IoU below 0.6");
        assertFalse(IntakeCrop.agree(box, null));
        assertFalse(IntakeCrop.agree(null, box));
    }
}
