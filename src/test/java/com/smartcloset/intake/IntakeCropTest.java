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
}
