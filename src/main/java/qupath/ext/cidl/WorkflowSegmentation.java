package qupath.ext.cidl;

import com.google.gson.*;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObjects;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.ImagePlane;
import qupath.lib.roi.ROIs;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

public final class WorkflowSegmentation {
    /** Whole-image mode uses every Z/T plane; annotation mode honors each saved ROI's plane. */
    static List<Prediction.Region> workflowRegions(ImageData<BufferedImage> data) {
        var hierarchy = data.getHierarchy();
        var areas = hierarchy.getAnnotationObjects().stream().filter(o -> o.hasROI() && o.getROI().isArea())
                .filter(object -> !"Workflow segmentation region".equals(object.getName()))
                .map(o -> new Prediction.Region(o, o.getROI())).toList();
        if (!areas.isEmpty()) return areas;
        var server = data.getServer();
        var parents = new java.util.HashMap<ImagePlane, qupath.lib.objects.PathObject>();
        hierarchy.getAnnotationObjects().stream().filter(object -> object.hasROI() && "Workflow segmentation region".equals(object.getName()))
                .forEach(object -> parents.putIfAbsent(object.getROI().getImagePlane(), object));
        var regions = new ArrayList<Prediction.Region>();
        for (int t = 0; t < server.nTimepoints(); t++) for (int z = 0; z < server.nZSlices(); z++) {
            var plane = ImagePlane.getPlane(z, t);
            var parent = parents.computeIfAbsent(plane, key -> {
                var roi = ROIs.createRectangleROI(0, 0, server.getWidth(), server.getHeight(), key);
                var object = PathObjects.createAnnotationObject(roi);
                object.setName("Workflow segmentation region");
                hierarchy.addObject(object);
                return object;
            });
            regions.add(new Prediction.Region(parent, parent.getROI()));
        }
        return List.copyOf(regions);
    }

    public static void validateRunSettings(JsonObject config) {
        if (config.isEmpty()) return;
        var saved = settings(config);
        if (saved.engine() == null)
            throw new IllegalArgumentException("Choose a supported segmentation method in Settings.");
        saved.withLocalModel();
    }

    public static JsonObject configure(QuPathGUI gui, ImageData<BufferedImage> image, JsonObject previous) {
        return configure(gui, gui.getStage(), image, previous);
    }

    public static JsonObject configure(QuPathGUI gui, javafx.stage.Window owner,
                                       ImageData<BufferedImage> image, JsonObject previous) {
        var gson = new Gson();
        var saved = previous.isEmpty() ? null : settings(previous);
        var result = Workspace.workflow(gui, owner, image, saved != null && saved.engine() != null ? saved : null);
        return result == null ? null : gson.toJsonTree(result).getAsJsonObject();
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> images, JsonObject settings, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        if (settings.isEmpty()) throw new IllegalArgumentException("Configure the segmentation step before running.");
        var s = settings(settings);
        if (s.engine() == null)
            throw new IllegalArgumentException("Choose a supported segmentation method in Settings.");
        s = s.withLocalModel();
        if (s.expansion() > 0 && !s.annotations()) {
            for (var entry : images) {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                var metadata = entry.readImageData();
                try (var server = metadata.getServer()) {
                    ExpansionCalibration.validate(server.getPixelCalibration(), entry.getImageName());
                }
            }
        }
        for (int i = 0; i < images.size(); i++) {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            var entry = images.get(i);
            final int index = i;
            var job = new Job(message -> progress.accept((double)index / images.size(), entry.getImageName() + " · " + message), gui == null);
            var monitor = Thread.ofVirtual().start(() -> {
                try {
                    while (!cancelled.getAsBoolean()) Thread.sleep(100);
                    job.cancel();
                } catch (InterruptedException ignored) {}
            });
            var data = entry.readImageData();
            try (var server = data.getServer()) {
                var areas = workflowRegions(data);
                Prediction.run(job, data, areas, s, folder.getFileName().toString());
                if (cancelled.getAsBoolean()) throw new CancellationException();
                var path = new java.util.concurrent.FutureTask<>(() -> {
                    if (cancelled.getAsBoolean() || gui != null && gui.getProject() != project) throw new CancellationException();
                    entry.saveImageData(data);
                    return null;
                });
                if (gui == null) path.run(); else javafx.application.Platform.runLater(path);
                path.get();
            } finally {
                monitor.interrupt();
            }
            progress.accept((double)(i + 1) / images.size(), entry.getImageName() + " · Saved");
        }
        return images;
    }

    private static Prediction.Settings settings(JsonObject config) {
        var values = config.deepCopy();
        if (!values.has("measurements")) values.addProperty("measurements", true);
        return new Gson().fromJson(values, Prediction.Settings.class);
    }

    private WorkflowSegmentation() {}
}
