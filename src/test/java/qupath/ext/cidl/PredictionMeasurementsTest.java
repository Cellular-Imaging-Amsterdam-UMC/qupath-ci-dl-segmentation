package qupath.ext.cidl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.WrappedBufferedImageServer;
import qupath.lib.regions.ImagePlane;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.ROIs;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class PredictionMeasurementsTest {
    @TempDir Path directory;

    @Test
    void spotiflowDetectionsKeepProbabilityAndReceiveShapeAndIntensity() throws Exception {
        var image = new BufferedImage(64, 64, BufferedImage.TYPE_BYTE_GRAY);
        for (int y=0; y<64; y++)
            for (int x=0; x<64; x++)
                image.getRaster().setSample(x, y, 0, 23);
        try (var server = new WrappedBufferedImageServer("spot-measurements", image)) {
            var plane = ImagePlane.getDefaultPlane();
            var roi = ROIs.createRectangleROI(0, 0, 64, 64, plane);
            var request = RegionRequest.createInstance(server.getPath(), 1.0, roi);
            var output = Files.writeString(directory.resolve("spots.tsv"), "31\t31\t0.8\n");
            var spots = Prediction.readSpots(output, request, roi, 3);
            assertEquals(1, spots.size());
            var settings = new com.google.gson.Gson().fromJson("{\"engine\":\"SPOTIFLOW\",\"downsample\":1}", Prediction.Settings.class);
            Prediction.addMeasurements(new Job(ignored -> {}), new ImageData<>(server), List.of(spots), settings);
            var measurements = spots.getFirst().getMeasurementList();
            assertEquals(0.8, measurements.get("Spotiflow: Probability"), 1e-6);
            assertTrue(measurements.getNames().stream().anyMatch(name -> name.contains("Area")));
            assertTrue(measurements.getNames().stream().anyMatch(name -> name.contains("Mean")
                    && Math.abs(measurements.get(name) - 23) < 1e-6));
        }
    }
}
