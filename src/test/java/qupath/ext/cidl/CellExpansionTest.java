package qupath.ext.cidl;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServerMetadata;
import qupath.lib.images.servers.WrappedBufferedImageServer;
import qupath.lib.objects.PathCellObject;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.objects.classes.PathClass;
import qupath.lib.regions.ImagePlane;
import qupath.lib.roi.ROIs;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CellExpansionTest {
    @Test
    void automaticIsStrictlyGreaterOnEitherNativeAxis() {
        assertFalse(ExpansionMethod.AUTO.usePython(2048, 2048));
        assertFalse(ExpansionMethod.AUTO.usePython(1023, 978));
        assertTrue(ExpansionMethod.AUTO.usePython(2049, 100));
        assertTrue(ExpansionMethod.AUTO.usePython(100, 2049));
        assertTrue(ExpansionMethod.AUTO.usePython(10500, 12515));
        assertFalse(ExpansionMethod.QUPATH.usePython(10500, 12515));
        assertTrue(ExpansionMethod.PYTHON.usePython(1023, 978));
    }

    @Test
    void methodDefaultsAndRoundTripsInWorkflowsAndPresets() {
        var gson = new Gson();
        var legacy = gson.fromJson("""
                {"engine":"STARDIST_QP","expansion":6,"expansionUnit":"um","python":""}
                """, Prediction.Settings.class);
        assertEquals(ExpansionMethod.AUTO, legacy.expansionMethod());
        for (var method : ExpansionMethod.values()) {
            var json = gson.toJsonTree(legacy).getAsJsonObject();
            json.addProperty("expansionMethod", method.name());
            var s = gson.fromJson(json, Prediction.Settings.class);
            assertEquals(method, gson.fromJson(gson.toJson(s), Prediction.Settings.class).expansionMethod());
            var options = ModelLibrary.Options.from(s);
            assertEquals(method, gson.fromJson(gson.toJson(options), ModelLibrary.Options.class).expansionMethod());
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CI_DL_TEST_PYTHON", matches = ".+")
    void expandAcrossTileEdgesWithSeparateRegionsAndAnisotropicSampling() throws Exception {
        var server = new WrappedBufferedImageServer("test", new BufferedImage(2049, 1024, BufferedImage.TYPE_BYTE_GRAY));
        server.setMetadata(new ImageServerMetadata.Builder(server.getMetadata()).pixelSizeMicrons(.5, 1).build());
        var data = new ImageData<>(server);
        var plane = ImagePlane.getPlane(2, 1);
        var area = ROIs.createRectangleROI(480, 480, 64, 64, plane);
        var region = new Prediction.Region(PathObjects.createAnnotationObject(area), area);
        var pathClass = PathClass.fromString("Cells");
        PathObject seed = PathObjects.createDetectionObject(ROIs.createRectangleROI(508, 508, 8, 8, plane), pathClass);
        seed.getMeasurementList().put("Probability", .75);
        PathObject small = PathObjects.createDetectionObject(ROIs.createRectangleROI(538, 504, 2, 2, plane));
        PathObject edge = PathObjects.createDetectionObject(ROIs.createRectangleROI(480, 480, 8, 8, plane));
        var settings = new Prediction.Settings(Engine.STARDIST_QP, System.getenv("CI_DL_TEST_PYTHON"), "", "cpu",
                null, 4, 0, null, 0, 0, 0, 3, 0, 0, false, false, false, false, null, false, 0, "um", 3.0, null, null);
        var log = new ArrayList<String>();
        var cells = Prediction.expandCells(new Job(log::add, true), data, List.of(region, region, region),
                List.of(List.of(seed, small), List.of(), List.of(edge)), settings);
        assertTrue(log.getFirst().contains("Python"));
        assertEquals(List.of(2, 0, 1), cells.stream().map(List::size).toList());
        var cell = assertInstanceOf(PathCellObject.class, cells.getFirst().getFirst());
        assertSame(seed.getROI(), cell.getNucleusROI());
        assertEquals(.75, cell.getMeasurementList().get("Probability"), .0001);
        assertEquals(pathClass, cell.getPathClass());
        var roi = cell.getROI();
        assertEquals(plane, roi.getImagePlane());
        assertEquals(502, roi.getBoundsX());
        assertEquals(505, roi.getBoundsY());
        assertEquals(20, roi.getBoundsWidth());
        assertEquals(14, roi.getBoundsHeight());
        assertEquals(6, cells.getFirst().getLast().getROI().getBoundsWidth());
        assertEquals(480, cells.getLast().getFirst().getROI().getBoundsX());
        assertEquals(480, cells.getLast().getFirst().getROI().getBoundsY());
    }
}
