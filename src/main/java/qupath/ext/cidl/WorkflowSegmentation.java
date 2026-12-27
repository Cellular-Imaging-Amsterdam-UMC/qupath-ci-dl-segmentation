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
        var replace = new javafx.beans.property.SimpleBooleanProperty(previous.has("replacePrevious")
                && previous.get("replacePrevious").getAsBoolean());
        var result = Workspace.workflow(gui, owner, image, saved != null && saved.engine() != null ? saved : null,replace);
        if (result == null) return null;
        var json = gson.toJsonTree(result).getAsJsonObject();
        json.addProperty("replacePrevious",replace.get());
        return json;
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> images, JsonObject settings, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        if (settings.isEmpty()) throw new IllegalArgumentException("Configure the segmentation step before running.");
        var s = settings(settings);
        if (s.engine() == null)
            throw new IllegalArgumentException("Choose a supported segmentation method in Settings.");
        s = s.withLocalModel();
        if (s.usesExpansion()) {
            for (var entry : images) {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                var metadata = entry.readImageData();
                try (var server = metadata.getServer()) {
                    ExpansionCalibration.validate(server.getPixelCalibration(), entry.getImageName());
                }
            }
        }
        var index = new java.util.concurrent.atomic.AtomicInteger();
        var runs = folder.toAbsolutePath().normalize().getParent().getParent();
        String owner = runs!=null && runs.endsWith("runs") && runs.getParent()!=null
                ? runs.getParent().getFileName().toString() : null;
        String id = folder.getFileName().toString();
        boolean replace=settings.has("replacePrevious") && settings.get("replacePrevious").getAsBoolean();
        if(replace && owner==null) throw new IllegalArgumentException("Replacement requires a workflow run directory.");
        var job = new Job(message -> {
            int i=index.get();
            if(i<images.size())progress.accept((double)i/images.size(),images.get(i).getImageName()+" · "+message);
        }, gui == null);
        if (images.size()>1) job.enableBatch();
        var monitor = Thread.ofVirtual().start(() -> {
            try {
                while (!cancelled.getAsBoolean()) Thread.sleep(100);
                job.cancel();
            } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        });
        long[] phases=new long[4];
        var details=new JsonArray();
        try (job) {
            for (int i=0;i<images.size();i++) {
                index.set(i);
                if(cancelled.getAsBoolean())throw new CancellationException();
                var entry=images.get(i);
                long opened=System.nanoTime();
                var data=entry.readImageData();
                try (var server=data.getServer()) {
                    if (replace) {
                        var old=data.getHierarchy().getDetectionObjects().stream().filter(o ->
                                id.equals(o.getMetadata().get("CI Workflow step"))
                                && owner.equals(o.getMetadata().get("CI Workflow name"))).toList();
                        if (!old.isEmpty()) data.getHierarchy().removeObjects(old,true);
                    }
                    var areas=workflowRegions(data);
                    phases[0]+=System.nanoTime()-opened;
                    Prediction.run(job,data,areas,s,id,owner,phases);
                    var counts=new java.util.TreeMap<Integer,Integer>();
                    for(int t=0;t<server.nTimepoints();t++)counts.put(t+1,0);
                    for(var obj:data.getHierarchy().getDetectionObjects())
                        if(id.equals(obj.getMetadata().get("CI Workflow step")) && obj.hasROI())
                            counts.merge(obj.getROI().getT()+1,1,Integer::sum);
                    var detail=new JsonObject();detail.addProperty("image",entry.getImageName());
                    detail.add("detectionsByFrame",new Gson().toJsonTree(counts));details.add(detail);
                    long saving=System.nanoTime();
                    job.check();
                    job.apply(()->{
                        if(cancelled.getAsBoolean() || gui!=null && gui.getProject()!=project)
                            throw new CancellationException();
                        try { entry.saveImageData(data); }
                        catch(java.io.IOException ex){throw new java.io.UncheckedIOException(ex);}
                    });
                    phases[3]+=System.nanoTime()-saving;
                }
                progress.accept((double)(i+1)/images.size(),entry.getImageName()+" · Saved");
            }
        } finally { monitor.interrupt(); }
        var record=new JsonObject();
        for(int i=0;i<4;i++)record.addProperty(List.of("read","processing","measurements","write").get(i),phases[i]/1e9);
        record.add("images",details);
        if(java.nio.file.Files.isDirectory(folder))
            java.nio.file.Files.writeString(folder.resolve("segmentation-metrics.json"),record.toString());
        return images;
    }

    private static Prediction.Settings settings(JsonObject config) {
        var values = config.deepCopy();
        if (!values.has("measurements")) values.addProperty("measurements", true);
        return new Gson().fromJson(values, Prediction.Settings.class);
    }

    private WorkflowSegmentation() {}
}
