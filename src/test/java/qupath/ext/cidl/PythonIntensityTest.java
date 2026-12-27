package qupath.ext.cidl;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import qupath.lib.analysis.features.ObjectMeasurements;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.WrappedBufferedImageServer;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.regions.ImagePlane;
import qupath.lib.roi.ROIs;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PythonIntensityTest {
    private static final ImagePlane PLANE = ImagePlane.getDefaultPlane();

    private static Prediction.Settings settings(String method) {
        var config = new com.google.gson.JsonObject();
        config.addProperty("engine", "STARDIST_QP");
        config.addProperty("python", System.getenv("CI_DL_TEST_PYTHON"));
        config.addProperty("downsample", 1);
        if (method != null) config.addProperty("intensityMethod", method);
        return new Gson().fromJson(config, Prediction.Settings.class);
    }

    private static PathObject cell(int x) {
        return PathObjects.createCellObject(ROIs.createEllipseROI(x, 1, 21, 17, PLANE),
                ROIs.createRectangleROI(x + 3, 5, 6, 8, PLANE), null, null);
    }

    @Test
    void defaultsAndOverridesDependOnTheActualWorkload() throws Exception {
        var roi = cell(7);
        var cells = Collections.nCopies(IntensityMethod.MIN_CELLS, roi);
        var gson = new Gson();
        assertEquals(IntensityMethod.AUTO, settings(null).intensityMethod());
        var saved = ModelLibrary.Options.from(settings("QUPATH"));
        assertEquals(IntensityMethod.QUPATH, gson.fromJson(gson.toJson(saved), ModelLibrary.Options.class).intensityMethod());
        try (var server = new WrappedBufferedImageServer("test", new BufferedImage(32, 32, BufferedImage.TYPE_USHORT_GRAY))) {
            assertTrue(IntensityMethod.AUTO.useHistogram(server,cells.subList(0,256),1));
            assertFalse(IntensityMethod.AUTO.useHistogram(server,cells.subList(0,255),1));
            assertTrue(IntensityMethod.HISTOGRAM.useHistogram(server,List.of(roi),1));
            assertFalse(IntensityMethod.HISTOGRAM.useHistogram(server,List.of(roi),2));
            assertFalse(IntensityMethod.PYTHON.useHistogram(server,cells,1));
            assertFalse(IntensityMethod.QUPATH.useHistogram(server,cells,1));
        }
        try (var server = new WrappedBufferedImageServer("test", new BufferedImage(32, 32, BufferedImage.TYPE_BYTE_GRAY))) {
            assertTrue(IntensityMethod.AUTO.usePython(server, cells, 1));
            assertFalse(IntensityMethod.AUTO.usePython(server, cells.subList(1, cells.size()), 1));
            assertFalse(IntensityMethod.AUTO.usePython(server, cells, 2));
            assertFalse(IntensityMethod.QUPATH.usePython(server, cells, 1));
            assertTrue(IntensityMethod.PYTHON.usePython(server, List.of(roi), 1));
            assertFalse(IntensityMethod.PYTHON.usePython(server, List.of(PathObjects.createAnnotationObject(roi.getROI())), 1));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CI_DL_TEST_PYTHON", matches = ".+")
    void matchesQuPathForEdgesOverlappingCellsAndEmptyCompartments() throws Exception {
        for (int type : new int[]{BufferedImage.TYPE_INT_RGB, BufferedImage.TYPE_USHORT_GRAY}) {
            var image = new BufferedImage(1040, 25, type);
            var random = new java.util.Random(5632);
            for (int y = 0; y < image.getHeight(); y++)
                for (int x = 0; x < image.getWidth(); x++)
                    for (int c = 0; c < image.getRaster().getNumBands(); c++)
                        image.getRaster().setSample(x, y, c, random.nextInt(65536));
            try (var server = new WrappedBufferedImageServer("test", image)) {
                var pixel = ROIs.createRectangleROI(1039, 24, 1, 1, PLANE);
                var cells = List.<PathObject>of(cell(501), cell(0), cell(515), cell(508),
                        PathObjects.createCellObject(pixel, pixel, null, null),
                        PathObjects.createCellObject(ROIs.createRectangleROI(0, 20, 4, 3, PLANE), null, null, null));
                var job = new Job(message -> {});
                for (var objects : List.of(cells, List.of(PathObjects.createDetectionObject(pixel)))) {
                    var expected = new ArrayList<java.util.Map<String, Double>>();
                    for (var obj : objects) {
                        ObjectMeasurements.addIntensityMeasurements(server, obj, 1,
                                EnumSet.allOf(ObjectMeasurements.Measurements.class),
                                List.of(ObjectMeasurements.Compartments.NUCLEUS, ObjectMeasurements.Compartments.CELL,
                                        ObjectMeasurements.Compartments.CYTOPLASM));
                        try (var list = obj.getMeasurementList()) {
                            var row = new java.util.LinkedHashMap<String, Double>();
                            for (var name : list.getNames()) row.put(name, list.get(name));
                            expected.add(row);
                            list.clear();
                            list.put("Probability", 0.75);
                        }
                    }
                    PythonIntensity.histogram(job, server, objects);
                    for (int i=0;i<objects.size();i++) {
                        try (var list=objects.get(i).getMeasurementList()) {
                            assertEquals(.75,list.get("Probability"));
                            assertEquals(expected.get(i).size()+1,list.size());
                            for (var value:expected.get(i).entrySet())
                                assertEquals(value.getValue().doubleValue(),list.get(value.getKey()),value.getKey());
                            list.clear();
                            list.put("Probability",.75);
                        }
                    }
                    PythonIntensity.measure(job, server, objects, settings("PYTHON"));
                    for (int i = 0; i < objects.size(); i++) {
                        var list = objects.get(i).getMeasurementList();
                        assertEquals(.75, list.get("Probability"));
                        assertEquals(expected.get(i).size() + 1, list.size());
                        for (var value : expected.get(i).entrySet())
                            assertEquals(value.getValue().doubleValue(), list.get(value.getKey()), value.getKey());
                    }
                }
            }
        }
    }

    @Test
    void rawRgbChannelsStayTheSameForAllBrightfieldTypes() throws Exception {
        var image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 16; y++)
            for (int x = 0; x < 16; x++) image.setRGB(x, y, 0x883CA1);
        try (var server = new WrappedBufferedImageServer("raw", image)) {
            for (var type : List.of(ImageData.ImageType.BRIGHTFIELD_H_E, ImageData.ImageType.BRIGHTFIELD_H_DAB,
                    ImageData.ImageType.BRIGHTFIELD_OTHER, ImageData.ImageType.OTHER)) {
                var obj = PathObjects.createDetectionObject(ROIs.createRectangleROI(2, 2, 7, 7, PLANE));
                Prediction.addMeasurements(new Job(s -> {}), new ImageData<>(server, type), List.of(List.of(obj)), settings(null));
                var list = obj.getMeasurementList();
                assertEquals(136, list.get("Red: Mean"));
                assertEquals(60, list.get("Green: Mean"));
                assertEquals(161, list.get("Blue: Mean"));
            }
        }
    }
}
