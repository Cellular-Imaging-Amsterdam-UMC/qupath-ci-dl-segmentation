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
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ExecutionException;
import qupath.lib.objects.PathObject;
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
        var saved = settings(settings);
        if (saved.engine() == null)
            throw new IllegalArgumentException("Choose a supported segmentation method in Settings.");
        var s = saved.withLocalModel();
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
        // The background measurement pass has no Python work and must not log
        // a previous field against the index of the current inference.
        var measurementJob=new Job(ignored->{},true);
        var monitor = Thread.ofVirtual().start(() -> {
            try {
                while (!cancelled.getAsBoolean()) Thread.sleep(100);
                measurementJob.cancel();
                job.cancel();
            } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        });
        long[] phases=new long[5];
        var details=new JsonArray();
        // One producer owns the Python session. Only detached, bounded histogram
        // measurements run in parallel. Attach and save in the original order.
        Pending pending=null;
        int pipelined=0;
        var worker=Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("ci-dl-measure").factory());
        try (job; measurementJob; worker) {
            for (int i=0;i<images.size();i++) {
                index.set(i);
                if(cancelled.getAsBoolean())throw new CancellationException();
                var entry=images.get(i);
                long opened=System.nanoTime();
                var data=entry.readImageData();
                boolean transferred=false;
                try {
                    var server=data.getServer();
                    if (replace) {
                        var old=data.getHierarchy().getDetectionObjects().stream().filter(o ->
                                id.equals(o.getMetadata().get("CI Workflow step"))
                                && owner.equals(o.getMetadata().get("CI Workflow name"))).toList();
                        if (!old.isEmpty()) data.getHierarchy().removeObjects(old,true);
                    }
                    var areas=workflowRegions(data);
                    long started=System.nanoTime();
                    phases[0]+=started-opened;
                    var results=Prediction.infer(job,data,areas,s);
                    long predicted=System.nanoTime();
                    phases[1]+=predicted-started;
                    if(pending!=null){
                        var previous=pending;
                        pending=null;
                        index.set(i-1);
                        previous.save(job,gui,project,s,id,owner,details,phases,opened,predicted,cancelled);
                        index.set(i);
                        progress.accept((double)i/images.size(),previous.entry().getImageName()+" · Saved");
                    }
                    boolean parallel=s.measurements() && i+1<images.size() && server.nTimepoints()==1 &&
                            server.nZSlices()==1 && server.getWidth()<=2048 && server.getHeight()<=2048 &&
                            server.nChannels()<=16 && Runtime.getRuntime().maxMemory()>=2L*1024*1024*1024 &&
                            !"cpu".equalsIgnoreCase(s.device()) && !Boolean.getBoolean("qupath.ci.serialFields") &&
                            s.intensityMethod().useHistogram(server,results.stream().flatMap(List::stream).toList(),s.downsample());
                    if(parallel){
                        var task=worker.submit(()->{
                            long start=System.nanoTime();
                            Prediction.addMeasurements(measurementJob,data,results,s);
                            return new Interval(start,System.nanoTime());
                        });
                        pending=new Pending(entry,data,areas,results,task);
                        transferred=true;
                        pipelined++;
                    }else{
                        if(s.measurements()){
                            long start=System.nanoTime();
                            Prediction.addMeasurements(job,data,results,s);
                            phases[2]+=System.nanoTime()-start;
                        }
                        var ready=new Pending(entry,data,areas,results,null);
                        transferred=true;
                        ready.save(job,gui,project,s,id,owner,details,phases,0,0,cancelled);
                        progress.accept((double)(i+1)/images.size(),entry.getImageName()+" · Saved");
                    }
                }finally{
                    if(!transferred)data.getServer().close();
                }
            }
        }finally{
            monitor.interrupt();
            if(pending!=null)pending.data().getServer().close();
        }
        var record=new JsonObject();
        for(int i=0;i<4;i++)record.addProperty(List.of("read","processing","measurements","write").get(i),phases[i]/1e9);
        record.addProperty("overlapSeconds",phases[4]/1e9);
        record.addProperty("pipelinedFields",pipelined);
        record.add("images",details);
        if(java.nio.file.Files.isDirectory(folder))
            java.nio.file.Files.writeString(folder.resolve("segmentation-metrics.json"),record.toString());
        return images;
    }

    private record Interval(long start,long end){}
    private record Pending(ProjectImageEntry<BufferedImage> entry,ImageData<BufferedImage> data,
            List<Prediction.Region> areas,List<List<PathObject>> results,Future<Interval> task) {
        void save(Job job,QuPathGUI gui,Project<BufferedImage> project,Prediction.Settings s,String id,String owner,
                  JsonArray details,long[] phases,long opened,long predicted,BooleanSupplier cancelled)throws Exception{
            try(var server=data.getServer()){
                if(task!=null){
                    try{
                        var measured=task.get();
                        phases[2]+=measured.end()-measured.start();
                        phases[4]+=Math.max(0,Math.min(predicted,measured.end())-Math.max(opened,measured.start()));
                    }catch(ExecutionException error){
                        if(error.getCause() instanceof Exception cause)throw cause;
                        throw error;
                    }
                }
                job.check();
                Prediction.attach(job,data,areas,s,id,owner,results);
                var counts=new java.util.TreeMap<Integer,Integer>();
                for(int t=0;t<server.nTimepoints();t++)counts.put(t+1,0);
                for(var obj:data.getHierarchy().getDetectionObjects())
                    if(id.equals(obj.getMetadata().get("CI Workflow step")) && obj.hasROI())
                        counts.merge(obj.getROI().getT()+1,1,Integer::sum);
                var detail=new JsonObject();detail.addProperty("image",entry.getImageName());
                detail.add("detectionsByFrame",new Gson().toJsonTree(counts));details.add(detail);
                long saving=System.nanoTime();
                job.apply(()->{
                    if(cancelled.getAsBoolean() || gui!=null && gui.getProject()!=project)
                        throw new CancellationException();
                    try { entry.saveImageData(data); }
                    catch(java.io.IOException ex){throw new java.io.UncheckedIOException(ex);}
                });
                phases[3]+=System.nanoTime()-saving;
            }
        }
    }

    private static Prediction.Settings settings(JsonObject config) {
        var values = config.deepCopy();
        if (!values.has("measurements")) values.addProperty("measurements", true);
        return new Gson().fromJson(values, Prediction.Settings.class);
    }

    private WorkflowSegmentation() {}
}
