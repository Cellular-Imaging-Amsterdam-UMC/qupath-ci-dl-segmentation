package qupath.ext.cidl;

import ij.process.ByteProcessor;
import qupath.imagej.tools.IJTools;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.PixelType;
import qupath.lib.objects.PathCellObject;
import qupath.lib.objects.PathObject;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.interfaces.ROI;

import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Sample with QuPath's ImageJ masks, calculate statistics in bounded NumPy batches. */
final class PythonIntensity {
    static final int TILE = 512;
    private static final List<String> FEATURES = List.of("Mean", "Median", "Min", "Max", "Std.Dev.", "Variance");
    private record Tile(int x, int y, int z, int t) {}
    private record Item(PathObject object, RegionRequest request) {}
    private record Samples(int[] sizes, byte[] values) {}

    static void measure(Job job, ImageServer<BufferedImage> server, List<PathObject> objects,
                        Prediction.Settings settings) throws Exception {
        if (objects.isEmpty()) return;
        boolean cells = objects.getFirst().isCell();
        int bytes = server.getPixelType() == PixelType.UINT8 ? 1 : 2;
        var batches = batches(server, objects, bytes, job);
        var names = names(server, cells);
        var work = Files.createTempDirectory("qupath-ci-intensity-");
        try {
            var order = new ArrayList<PathObject>(objects.size());
            try (var sizes = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(work.resolve("counts.bin"))));
                 var samples = new BufferedOutputStream(Files.newOutputStream(work.resolve("samples.bin")))) {
                for (int i = 0; i < batches.size(); i += 8) {
                    job.check();
                    if (i % 80 == 0) job.log("Sampling intensities · " + order.size() + " of " + objects.size());
                    var chunk = batches.subList(i, Math.min(i + 8, batches.size()));
                    var outputs = chunk.parallelStream().map(items -> {
                        try {
                            return sample(job, server, items, bytes);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }).toList();
                    for (int j = 0; j < chunk.size(); j++) {
                        var items = chunk.get(j);
                        for (int k = 0; k < items.size(); k++) {
                            var output = outputs.get(j).get(k);
                            order.add(items.get(k).object());
                            for (int n : output.sizes()) sizes.writeInt(n);
                            samples.write(output.values());
                        }
                    }
                }
            }
            String python = settings.python();
            if (python == null || python.isBlank()) python = Engine.defaultPython(settings.engine().id);
            job.python(python.isBlank() ? "python" : python, work, Map.of(
                    "task", "intensity", "objects", order.size(), "channels", server.nChannels(),
                    "cells", cells, "bytes", bytes));
            var output = work.resolve("intensity.bin");
            if (Files.size(output) != (long)order.size() * names.size() * Double.BYTES)
                throw new IOException("Unexpected size for Python intensity results.");
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(output)))) {
                for (var object : order) {
                    job.check();
                    try (var list = object.getMeasurementList()) {
                        for (var name : names) list.put(name, in.readDouble());
                    }
                }
            }
        } finally {
            Job.cleanup(work, job::log);
        }
    }

    private static List<List<Item>> batches(ImageServer<BufferedImage> server, List<PathObject> objects,
                                              int bytes, Job job) {
        var groups = new LinkedHashMap<Tile, List<Item>>();
        for (var object : objects) {
            job.check();
            var req = RegionRequest.createInstance(server.getPath(), 1, object.getROI()).pad2D(2, 2)
                    .intersect2D(0, 0, server.getWidth(), server.getHeight());
            var tile = new Tile(req.getX() / TILE, req.getY() / TILE, req.getZ(), req.getT());
            groups.computeIfAbsent(tile, key -> new ArrayList<>()).add(new Item(object, req));
        }
        // Bound each task by the sum of object bounding boxes, even for overlapping detections.
        var batches = new ArrayList<List<Item>>();
        for (var group : groups.values()) {
            long total = 0;
            int start = 0;
            for (int i = 0; i < group.size(); i++) {
                var req = group.get(i).request();
                long size = (long)req.getWidth() * req.getHeight() * server.nChannels() * bytes;
                if (i > start && total + size > 8_388_608) {
                    batches.add(group.subList(start, i));
                    total = 0;
                    start = i;
                }
                total += size;
            }
            batches.add(group.subList(start, group.size()));
        }
        return batches;
    }

    /** Use exactly the same masks, channel order and bounded tile groups as the Python path. */
    static void histogram(Job job, ImageServer<BufferedImage> server, List<PathObject> objects) {
        if (objects.isEmpty()) return;
        int bytes = server.getPixelType() == PixelType.UINT8 ? 1 : 2;
        var batches = batches(server, objects, bytes, job);
        var names = names(server, objects.getFirst().isCell());
        for (int i=0; i<batches.size(); i+=8) {
            job.check();
            batches.subList(i, Math.min(i+8, batches.size())).parallelStream().forEach(items -> {
                try {
                    var samples = sample(job, server, items, bytes);
                    var histogram = new HistogramStats(bytes);
                    for (int j=0; j<items.size(); j++) {
                        job.check();
                        var pixels = samples.get(j);
                        try (var list = items.get(j).object().getMeasurementList()) {
                            histogram.write(pixels.values(), pixels.sizes(), server.nChannels(), names, list);
                        }
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }

    private static List<String> names(ImageServer<?> server, boolean cells) {
        var names = new ArrayList<String>();
        for (var prefix : cells ? List.of("Nucleus: ", "Cytoplasm: ", "Cell: ") : List.of(""))
            for (var channel : server.getMetadata().getChannels())
                for (var feature : FEATURES)
                    names.add(prefix + channel.getName() + ": " + feature);
        return names;
    }

    private static byte[] mask(ROI roi, RegionRequest request) {
        var ip = new ByteProcessor(request.getWidth(), request.getHeight());
        if (roi != null) {
            ip.setValue(1);
            ip.fill(IJTools.convertToIJRoi(roi, -request.getX(), -request.getY(), 1));
        }
        return (byte[])ip.getPixels();
    }

    // Keep an object whole, even if its bounds cross multiple server tiles.
    private static List<Samples> sample(Job job, ImageServer<BufferedImage> server, List<Item> items,
                                         int bytes) throws IOException {
        int left = Integer.MAX_VALUE, top = Integer.MAX_VALUE, right = 0, bottom = 0;
        for (var item : items) {
            var req = item.request();
            left = Math.min(left, req.getX());
            top = Math.min(top, req.getY());
            right = Math.max(right, req.getX() + req.getWidth());
            bottom = Math.max(bottom, req.getY() + req.getHeight());
        }
        var first = items.getFirst().request();
        var tile = RegionRequest.createInstance(server.getPath(), 1, left, top, right - left, bottom - top,
                first.getZ(), first.getT());
        var image = server.readRegion(tile);
        var raster = image.getRaster();
        int channels = server.nChannels();
        if (image.getWidth() != tile.getWidth() || image.getHeight() != tile.getHeight()
                || raster.getNumBands() < channels || image.getColorModel() instanceof java.awt.image.IndexColorModel)
            throw new IOException("Unexpected tile size or channel layout.");
        var output = new ArrayList<Samples>(items.size());
        for (var item : items) {
            job.check();
            var req = item.request();
            var roi = mask(item.object().getROI(), req);
            var nucleus = item.object() instanceof PathCellObject cell ? mask(cell.getNucleusROI(), req) : null;
            // Keep exclusive nucleus pixels (e.g. at rounded boundaries), shared pixels, then cytoplasm.
            // Each compartment is now one contiguous slice. Overlapping objects remain independent.
            int[] sizes = new int[nucleus == null ? 1 : 3];
            int count = 0;
            for (int i = 0; i < roi.length; i++) {
                int group = nucleus == null ? roi[i] : (nucleus[i] != 0 ? 1 + roi[i] : 3 * roi[i]);
                roi[i] = (byte)group;
                if (group > 0) {
                    sizes[group - 1]++;
                    count++;
                }
            }
            int[] offsets = new int[sizes.length];
            for (int i = 1; i < sizes.length; i++)
                offsets[i] = offsets[i - 1] + sizes[i - 1] * channels * bytes;
            byte[] values = new byte[count * channels * bytes];
            int x = req.getX() - left, y = req.getY() - top;
            int[] pixels = raster.getPixels(x, y, req.getWidth(), req.getHeight(), (int[])null);
            for (int i = 0; i < roi.length; i++) {
                int group = roi[i] - 1;
                if (group < 0) continue;
                int dest = offsets[group];
                int src = i * raster.getNumBands();
                for (int c = 0; c < channels; c++) {
                    int value = pixels[src + c];
                    values[dest++] = (byte)value;
                    if (bytes == 2) values[dest++] = (byte)(value >>> 8);
                }
                offsets[group] = dest;
            }
            output.add(new Samples(sizes, values));
        }
        return output;
    }

    private PythonIntensity() {}
}
