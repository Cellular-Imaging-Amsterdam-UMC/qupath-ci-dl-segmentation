package qupath.ext.cidl;

import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.util.AffineTransformation;
import qupath.lib.analysis.images.ContourTracing;
import qupath.lib.analysis.images.SimpleImages;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.GeometryTools;
import qupath.lib.roi.RoiTools;
import qupath.lib.roi.interfaces.ROI;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/** Sparse exchange at full image resolution. One Python job per image, one label space per ROI. */
final class PythonExpansion {
    private PythonExpansion() {}

    static List<List<PathObject>> run(Job job, ImageServer<?> server, List<Prediction.Region> regions,
                                      List<List<PathObject>> nuclei, Prediction.Settings settings) throws Exception {
        if (nuclei.stream().allMatch(List::isEmpty)) return nuclei;
        var calibration = server.getPixelCalibration();
        boolean physical = "um".equals(settings.expansionUnit());
        var config = Map.<String, Object>of("task", "expand_cells",
                "width", server.getWidth(), "height", server.getHeight(),
                "counts", nuclei.stream().map(List::size).toList(),
                "dx", physical ? calibration.getPixelWidthMicrons() : 1,
                "dy", physical ? calibration.getPixelHeightMicrons() : 1,
                "distance", settings.expansion());
        String python = settings.python();
        if (python == null || python.isBlank()) python = Engine.defaultPython(settings.engine().id);
        var work = Files.createTempDirectory("qupath-ci-expand-");
        try {
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(work.resolve("nuclei.bin"))))) {
                for (var group : nuclei) {
                    for (var object : group) {
                        job.check();
                        writeNucleus(out, object.getROI());
                    }
                }
            }
            try {
                job.python(python.isBlank() ? "python" : python, work, config);
            } catch (IOException e) {
                job.check();
                throw new IOException("Python cell expansion failed. Check the Python executable, NumPy and SciPy "
                        + "or select QuPath under Advanced settings → Cell expansion method. " + e.getMessage(), e);
            }
            job.log("Creating QuPath cells…");
            var results = new ArrayList<List<PathObject>>();
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(work.resolve("cells.bin"))))) {
                for (int i = 0; i < regions.size(); i++) {
                    job.check();
                    results.add(readCells(job, in, server, regions.get(i).roi(), nuclei.get(i), settings.maxCellSizeRatio()));
                }
                if (in.read() != -1) throw new IOException("Unexpected trailing cell data.");
            }
            return results;
        } finally {
            Job.cleanup(work, job::log);
        }
    }

    // One big-endian (x,y,w,h) header and one byte per pixel. Drawing once avoids tile-edge rounding.
    private static void writeNucleus(DataOutputStream out, ROI roi) throws IOException {
        var shape = RoiTools.getShape(roi);
        var box = shape.getBounds();
        checkSize(box.width, box.height);
        var mask = new BufferedImage(box.width, box.height, BufferedImage.TYPE_BYTE_GRAY);
        var graphics = mask.createGraphics();
        try {
            graphics.translate(-box.x, -box.y);
            graphics.setColor(Color.WHITE);
            graphics.fill(shape);
        } finally {
            graphics.dispose();
        }
        out.writeInt(box.x);
        out.writeInt(box.y);
        out.writeInt(box.width);
        out.writeInt(box.height);
        out.write(((DataBufferByte)mask.getRaster().getDataBuffer()).getData());
    }

    private static void checkSize(int width, int height) {
        if (width <= 0 || height <= 0 || (long)width * height > (1L << 24))
            throw new IllegalArgumentException("Invalid or oversized individual cell mask. Check calibration and expansion distance.");
    }

    private record Run(int y, int start, int end) {}

    private static List<PathObject> readCells(Job job, DataInputStream in, ImageServer<?> server,
                                               ROI region, List<PathObject> nuclei, double ratio) throws IOException {
        var spans = new ArrayList<List<Run>>(nuclei.size());
        for (int i = 0; i < nuclei.size(); i++) spans.add(new ArrayList<>());
        while (true) {
            job.check();
            int id = in.readInt(), y = in.readInt(), start = in.readInt(), end = in.readInt();
            if (id == 0 && y == 0 && start == 0 && end == 0) break;
            if (id < 1 || id > nuclei.size() || y < 0 || y >= server.getHeight()
                    || start < 0 || end <= start || end > server.getWidth())
                throw new IOException("Invalid Python cell span for label " + id);
            spans.get(id - 1).add(new Run(y, start, end));
        }

        var area = region.getGeometry();
        var withoutPixels = new AtomicInteger();
        // Labels are independent after stitching. Preserve label order and leave the hierarchy to the caller.
        var indices = IntStream.range(0, nuclei.size());
        if (nuclei.size() >= 256) indices = indices.parallel();
        var cells = indices.<PathObject>mapToObj(i -> {
            job.check();
            var seed = nuclei.get(i);
            var nucleus = seed.getROI();
            var runs = spans.get(i);
            // Subpixel or completely occluded seeds can have no unique label pixels.
            ROI cell = nucleus;
            if (!runs.isEmpty()) {
                var traced = trace(runs, nucleus);
                var outline = traced.getGeometry();
                var limited = GeometryTools.ensurePolygonal(limitSize(outline, nucleus, ratio));
                var bounded = Prediction.clip(limited, area);
                if (bounded == outline && traced.getImagePlane().equals(nucleus.getImagePlane()))
                    cell = traced;
                else if (bounded.getArea() > 0)
                    cell = GeometryTools.geometryToROI(GeometryTools.ensurePolygonal(bounded), nucleus.getImagePlane());
            }
            if (cell == nucleus) withoutPixels.incrementAndGet();
            return PathObjects.createCellObject(cell, nucleus, seed.getPathClass(), seed.getMeasurementList());
        }).toList();
        if (withoutPixels.get() > 0)
            job.log("Kept the nucleus outline for " + withoutPixels + " cell(s) without raster pixels.");
        return cells;
    }

    // Stitch the runs of a single label before tracing. No full-slide label image is needed.
    private static ROI trace(List<Run> runs, ROI nucleus) {
        int left = Integer.MAX_VALUE, top = Integer.MAX_VALUE, right = 0, bottom = 0;
        for (var run : runs) {
            left = Math.min(left, run.start);
            right = Math.max(right, run.end);
            top = Math.min(top, run.y);
            bottom = Math.max(bottom, run.y + 1);
        }
        int width = right - left, height = bottom - top;
        checkSize(width, height);
        float[] pixels = new float[width * height];
        for (var run : runs) {
            int offset = (run.y - top) * width - left;
            Arrays.fill(pixels, offset + run.start, offset + run.end, 1f);
        }
        var request = RegionRequest.createInstance("cell", 1, left, top, width, height, nucleus.getZ(), nucleus.getT());
        var traced = ContourTracing.createROIs(SimpleImages.createFloatImage(pixels, width, height), request, 1, 1);
        return traced.values().iterator().next();
    }

    // Same linear ratio as CellTools. Uniform scaling about the convex hull centroid
    // commutes with the conversion between pixel and physical coordinates.
    private static Geometry limitSize(Geometry outline, ROI nucleus, double ratio) {
        var hull = nucleus.getGeometry().convexHull();
        var center = hull.getCentroid();
        var limit = AffineTransformation.scaleInstance(ratio, ratio, center.getX(), center.getY()).transform(hull);
        return Prediction.clip(outline, limit);
    }
}
