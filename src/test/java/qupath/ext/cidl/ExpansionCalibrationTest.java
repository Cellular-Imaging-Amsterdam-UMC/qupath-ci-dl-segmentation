package qupath.ext.cidl;

import org.junit.jupiter.api.Test;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.*;
import qupath.lib.regions.ImagePlane;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.ROIs;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ExpansionCalibrationTest {
    @Test
    void rejectsMissingAndImplausibleCalibrationBeforeReadingPixelsOrLoadingAModel() {
        for (double size : new double[]{352.7777777778, 2.0001, 0, -1, Double.NaN,
                Double.POSITIVE_INFINITY, 0.0009}) {
            PixelCalibration metadata;
            try { metadata = new PixelCalibration.Builder().pixelSizeMicrons(size, .34).build(); }
            catch (IllegalArgumentException rejectedByQuPath) { metadata = new PixelCalibration.Builder().build(); }
            checkPreflight(metadata);
        }
        checkPreflight(new PixelCalibration.Builder().build());
    }

    private static void checkPreflight(PixelCalibration calibration) {
        var reads = new AtomicInteger();
        var server = new WrappedBufferedImageServer("test-calibration", new BufferedImage(64, 64, BufferedImage.TYPE_BYTE_GRAY)) {
            @Override public BufferedImage readRegion(RegionRequest request) {
                reads.incrementAndGet();
                throw new AssertionError("Invalid calibration must stop before reading a pixel");
            }
        };
        if (calibration.hasPixelSizeMicrons())
            server.setMetadata(new ImageServerMetadata.Builder(server.getMetadata())
                    .pixelSizeMicrons(calibration.getPixelWidthMicrons(), calibration.getPixelHeightMicrons()).build());
        var settings = new Prediction.Settings(Engine.CELLPOSE, "never executed", "never loaded", "cpu",
                new Channels(new Channels.Choice(0, "Channel 1"), Channels.NONE), 1, 0, null, 0.4, 1, 1,
                2.0, 0, 0, false, false, true, false, null, false, 0, "um");
        var error = assertThrows(IllegalArgumentException.class, () ->
                Prediction.compute(new Job(message -> fail("A backend started")), new ImageData<>(server), List.of(), settings));
        assertTrue(error.getMessage().contains("missing or implausible X/Y calibration"));
        assertEquals(0, reads.get());
    }

    @Test
    void acceptsAnisotropyAndBothBounds() {
        assertDoesNotThrow(() -> ExpansionCalibration.validate(new PixelCalibration.Builder()
                .pixelSizeMicrons(0.34, 0.50).build(), "anisotropic"));
        assertDoesNotThrow(() -> ExpansionCalibration.validate(new PixelCalibration.Builder()
                .pixelSizeMicrons(0.001, 2.0).build(), "lower and upper limits"));
    }

    @Test
    void oneMicrometerExpandsTwoPixelsInXAndOneInY() {
        var nucleus = ROIs.createRectangleROI(16, 16, 16, 16, ImagePlane.getDefaultPlane()).getGeometry();
        var calibration = new PixelCalibration.Builder().pixelSizeMicrons(.5, 1).build();
        var bounds = ExpansionCalibration.expand(nucleus, 1, "um", calibration).getEnvelopeInternal();
        assertEquals(14, bounds.getMinX(), .05);
        assertEquals(15, bounds.getMinY(), .05);
        assertEquals(34, bounds.getMaxX(), .05);
        assertEquals(33, bounds.getMaxY(), .05);
    }
}
