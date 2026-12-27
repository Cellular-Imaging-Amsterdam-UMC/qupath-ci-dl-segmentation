package qupath.ext.cidl;

import org.locationtech.jts.geom.Geometry;
import qupath.lib.analysis.features.ObjectMeasurements;
import qupath.lib.analysis.images.ContourTracing;
import qupath.lib.analysis.images.SimpleImages;
import qupath.lib.images.ImageData;
import qupath.lib.objects.CellTools;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.objects.classes.PathClass;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.GeometryTools;
import qupath.lib.roi.ROIs;
import qupath.lib.roi.interfaces.ROI;
import qupath.opencv.ops.ImageOp;
import qupath.opencv.ops.ImageOps;

import java.awt.image.BufferedImage;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class Prediction {
    private static final String SPOT_SOURCE = "ci.dl.spotiflow";
    private static final String WORKFLOW_STEP = "CI Workflow step";

    record Region(PathObject parent, ROI roi) {}
    record Settings(Engine engine, String python, String model, String device, Channels channels,
                    double downsample, double diameter, Double threshold, double flowThreshold,
                    int minDistance, double spotRadius, double expansion, int mean, double gaussian,
                    boolean annotations, boolean excludeBorder, boolean measurements, boolean replaceSpots,
                    Double nms, boolean cells, double pixelSize, String expansionUnit, Double maxCellSizeRatio,
                    ExpansionMethod expansionMethod, IntensityMethod intensityMethod) {
        Settings {
            maxCellSizeRatio = ExpansionCalibration.maxCellSizeRatio(maxCellSizeRatio);
            if (expansionMethod == null) expansionMethod = ExpansionMethod.AUTO;
            if (intensityMethod == null) intensityMethod = IntensityMethod.AUTO;
        }

        boolean usesExpansion() {
            return expansion > 0 && !annotations && !cells && engine != Engine.SPOTIFLOW;
        }

        Settings withLocalModel() {
            var local = engine.requireLocalModel(model, false);
            return new Settings(engine, python, local, device, channels, downsample, diameter, threshold,
                    flowThreshold, minDistance, spotRadius, expansion, mean, gaussian, annotations, excludeBorder,
                    measurements, replaceSpots, nms, cells, pixelSize, expansionUnit, maxCellSizeRatio, expansionMethod, intensityMethod);
        }
    }
    private record Export(PatchIO.Patch patch, RegionRequest request, Path output) {}

    static void run(Job job, ImageData<BufferedImage> image, List<Region> regions, Settings s) throws Exception {
        run(job, image, regions, s, null);
    }

    static void run(Job job, ImageData<BufferedImage> image, List<Region> regions, Settings s, String workflowStep)
            throws Exception {
        run(job,image,regions,s,workflowStep,null);
    }

    static void run(Job job, ImageData<BufferedImage> image, List<Region> regions, Settings s, String workflowStep,
                    String workflowName) throws Exception {
        run(job,image,regions,s,workflowStep,workflowName,null);
    }

    static void run(Job job, ImageData<BufferedImage> image,List<Region> regions,Settings s,String workflowStep,
                    String workflowName,long[] phases)throws Exception{
        var results = compute(job, image, regions, s, phases);
        attach(job,image,regions,s,workflowStep,workflowName,results);
    }

    static void attach(Job job, ImageData<BufferedImage> image,List<Region> regions,Settings s,String workflowStep,
                       String workflowName,List<List<PathObject>> results)throws Exception {
        job.apply(() -> {
            var hierarchy = image.getHierarchy();
            for (var region : regions) {
                var parent = region.parent();
                if (!region.roi().equals(parent.getROI()) || parent.getLevel() < 1
                        || root(parent) != hierarchy.getRootObject())
                    throw new IllegalStateException("A selected prediction region was edited or removed. Run prediction again.");
            }
            int total = 0;
            for (int i = 0; i < regions.size(); i++) {
                var parent = regions.get(i).parent();
                var objects = results.get(i);
                if (s.engine() == Engine.SPOTIFLOW && s.replaceSpots()) {
                    var existing = parent.getChildObjects().stream()
                                                        .filter(object -> "true".equals(object.getMetadata().get(SPOT_SOURCE)))
                            .filter(object -> workflowStep == null || workflowStep.equals(object.getMetadata().get(WORKFLOW_STEP))).toList();
                    hierarchy.removeObjects(existing, true);
                }
                for (var object : objects) {
                    if (workflowStep != null) object.getMetadata().put(WORKFLOW_STEP, workflowStep);
                    if (workflowName != null) object.getMetadata().put("CI Workflow name",workflowName);
                    hierarchy.addObjectBelowParent(parent, object, false);
                }
                if (s.engine() == Engine.SPOTIFLOW) {
                    var count = parent.getChildObjects().stream().filter(PathObject::isDetection)
                            .filter(object -> PathClass.fromString("Foci").equals(object.getPathClass())).count();
                    parent.getMeasurementList().put("Foci: Count", count);
                    parent.getMeasurementList().close();
                }
                total += objects.size();
            }
            if (total > 0 || s.engine() == Engine.SPOTIFLOW)
                hierarchy.fireHierarchyChangedEvent(Prediction.class);
            job.log("Added " + total + " object(s).");
        });
    }

    static List<List<PathObject>> compute(Job job, ImageData<BufferedImage> image, List<Region> regions, Settings s)
            throws Exception {
        return compute(job,image,regions,s,null);
    }

    private static List<List<PathObject>> compute(Job job,ImageData<BufferedImage> image,List<Region> regions,
            Settings s,long[] phases)throws Exception{
        long started=System.nanoTime();
        var results = infer(job,image,regions,s);
        long measured=System.nanoTime();
        if (phases!=null)phases[1]+=measured-started;
        if (s.measurements()){
            addMeasurements(job, image, results, s);
            if(phases!=null)phases[2]+=System.nanoTime()-measured;
        }
        return results;
    }

    static List<List<PathObject>> infer(Job job,ImageData<BufferedImage> image,List<Region> regions,Settings s)
            throws Exception {
        validateExpansion(image, s);
        s = s.withLocalModel();
        var channels = s.channels().resolve(image.getServer());
        var results = s.engine() == Engine.STARDIST_QP ? starDist(job, image, regions, s, channels.getFirst())
                : runPython(job, image, regions, s, channels);
        if (s.usesExpansion())
            results = expandCells(job, image, regions, results, s);
        return results;
    }

    static List<List<PathObject>> expandCells(Job job, ImageData<BufferedImage> image, List<Region> regions,
                                              List<List<PathObject>> nuclei, Settings s) throws Exception {
        var server = image.getServer();
        var calibration = server.getPixelCalibration();
        boolean python = s.expansionMethod().usePython(server.getWidth(), server.getHeight());
        job.log("Cell expansion · " + (python ? "Python (tiled)" : "QuPath")
                + " · " + server.getWidth() + " × " + server.getHeight() + " px");
        if (python)
            return PythonExpansion.run(job, server, regions, nuclei, s);

        var results = new ArrayList<List<PathObject>>();
        for (int i = 0; i < regions.size(); i++) {
            var area = regions.get(i).roi().getGeometry();
            var cells = new ArrayList<PathObject>();
            for (var object : nuclei.get(i)) {
                job.check();
                var nucleus = object.getROI();
                var expanded = ExpansionCalibration.expand(nucleus.getGeometry(), s.expansion(),
                        s.expansionUnit(), s.maxCellSizeRatio(), calibration);
                var cell = GeometryTools.geometryToROI(clip(expanded, area), nucleus.getImagePlane());
                cells.add(PathObjects.createCellObject(cell, nucleus, object.getPathClass(), object.getMeasurementList()));
            }
            results.add(cells.isEmpty() ? cells : CellTools.constrainCellOverlaps(cells));
        }
        return results;
    }

    static void validateExpansion(ImageData<BufferedImage> image, Settings settings) {
        if (settings.usesExpansion())
            ExpansionCalibration.validate(image.getServer().getPixelCalibration(), image.getServerPath());
    }

    static void addMeasurements(Job job, ImageData<BufferedImage> image,
                                List<List<PathObject>> results, Settings settings) throws Exception {
        var server = image.getServer();
        var calibration = server.getPixelCalibration();
        var objects = results.stream().flatMap(List::stream).toList();
        if (objects.isEmpty()) return;
        if (settings.intensityMethod().useHistogram(server, objects, settings.downsample())) {
            job.log("Intensity measurements · Fast histogram · " + objects.size() + " objects");
            for (var object:objects) {
                job.check();
                ObjectMeasurements.addShapeMeasurements(object, calibration);
            }
            PythonIntensity.histogram(job,server,objects);
            return;
        }
        boolean python = settings.intensityMethod().usePython(server, objects, settings.downsample());
        job.log("Intensity measurements · " + (python ? "Python" : "QuPath") + " · " + objects.size() + " objects");
        if (python) {
            for (var object : objects) {
                job.check();
                ObjectMeasurements.addShapeMeasurements(object, calibration);
            }
            try {
                PythonIntensity.measure(job, server, objects, settings);
                return;
            } catch (java.io.IOException | java.io.UncheckedIOException error) {
                job.check();
                if (settings.intensityMethod() != IntensityMethod.AUTO) throw error;
                job.log("Python intensity measurements unavailable. Using QuPath. " + error.getMessage());
            }
        }
        var measurements = java.util.EnumSet.allOf(ObjectMeasurements.Measurements.class);
        var compartments = java.util.EnumSet.of(ObjectMeasurements.Compartments.NUCLEUS,
                ObjectMeasurements.Compartments.CYTOPLASM, ObjectMeasurements.Compartments.CELL);
        for (var object : objects) {
            job.check();
            if (!python) ObjectMeasurements.addShapeMeasurements(object, calibration);
            ObjectMeasurements.addIntensityMeasurements(server, object, settings.downsample(), measurements, compartments);
        }
    }

    static List<Region> selectedRegions(ImageData<BufferedImage> data) {
        return data.getHierarchy().getSelectionModel().getSelectedObjects().stream()
                .filter(object -> (object.isAnnotation() || object.isTMACore()) && object.hasROI()
                        && object.getROI().isArea() && !object.getROI().isEmpty())
                .map(object -> new Region(object, object.getROI())).toList();
    }

    private static PathObject root(PathObject object) {
        while (object.getParent() != null)
            object = object.getParent();
        return object;
    }

    private static List<List<PathObject>> runPython(Job job, ImageData<BufferedImage> image,
            List<Region> regions, Settings s, List<Integer> channels) throws Exception {
        var server=image.getServer();
        int max=PredictionTiles.limit(server,channels.size(),Runtime.getRuntime().maxMemory());
        var results=new ArrayList<List<PathObject>>();
        boolean local=!job.isBatch();
        if(local)job.enableBatch();
        try {
            for(int i=0;i<regions.size();i++){
                var region=regions.get(i);
                job.log("Predicting region "+(i+1)+" of "+regions.size());
                var area=PredictionTiles.bounds(server,region.roi(),s.downsample());
                results.add(PredictionTiles.run(job,area,Math.min(max,job.predictionLimit),s.engine()!=Engine.SPOTIFLOW,
                        request->predictPatch(job,image,region,s,channels,request)));
            }
            return results;
        } finally {
            if(local)job.close();
        }
    }

    private static List<PathObject> predictPatch(Job job,ImageData<BufferedImage> image,
            Region region,Settings s,List<Integer> channels,RegionRequest request) throws Exception {
        var work = Files.createTempDirectory("qupath-ci-predict-");
        try {
            var patch=PatchIO.export(job,image.getServer(),request,channels,work.resolve("tile.image"));
            var export=new Export(patch,request,work.resolve("tile.prediction"));
            var config = new LinkedHashMap<String, Object>();
            config.put("task", "predict");
            config.put("engine", s.engine().id);
            config.put("model", s.model());
            config.put("device", s.device());
            config.put("diameter", s.diameter());
            config.put("threshold", s.threshold());
            config.put("flow_threshold", s.flowThreshold());
            config.put("min_distance", s.minDistance());
            config.put("exclude_border", s.excludeBorder());
            config.put("mean", s.mean());
            config.put("gaussian", s.gaussian());
            config.put("nms", s.nms());
            config.put("cells", s.cells());
            config.put("pixel_size", s.pixelSize() * s.downsample());
            config.put("patches",List.of(patch.target(export.output(),"prediction")));
            job.python(s.python(), work, config);
            job.check();
            return s.engine()==Engine.SPOTIFLOW ? readSpots(export.output(),request,region.roi(),s.spotRadius())
                    : readMasks(job,export,region.roi(),image,s);
        } finally {
            Job.cleanup(work, job::log);
        }
    }

    private static List<PathObject> readMasks(Job job, Export e, ROI region, ImageData<BufferedImage> data,
                                              Settings s) throws Exception {
        int width = e.patch().width();
        int height = e.patch().height();
        var labels = PatchIO.readLabels(job, e.output(), width, height);
        var rois = ContourTracing.createROIs(SimpleImages.createFloatImage(labels, width, height), e.request(), 1, -1);
        var parentGeometry = region.getGeometry();
        var objects = new ArrayList<PathObject>();
        var pathClass = segmentationClass(s);
        for (var roi : rois.values()) {
            job.check();
            if (s.excludeBorder() && touchesImage(roi, data))
                continue;
            var geometry = clip(roi.getGeometry(), parentGeometry);
            if (geometry.getArea() == 0)
                continue;
            var nucleus = GeometryTools.geometryToROI(geometry, region.getImagePlane());
            if (s.annotations()) {
                objects.add(PathObjects.createAnnotationObject(nucleus, pathClass));
            } else {
                objects.add(PathObjects.createDetectionObject(nucleus, pathClass));
            }
        }
        return objects;
    }

    static Geometry clip(Geometry geometry, Geometry parent) {
        return parent.covers(geometry) ? geometry : geometry.intersection(parent);
    }

    static List<PathObject> readSpots(Path output, RegionRequest request, ROI region, double radius) throws java.io.IOException {
        var result = new ArrayList<PathObject>();
        double ds = request.getDownsample();
        var pathClass = PathClass.fromString("Foci");
        try (var lines = Files.newBufferedReader(output)) {
            for (String line; (line = lines.readLine()) != null; ) {
                var fields = line.split("\t");
                if (fields.length != 3)
                    throw new IllegalArgumentException("Spotiflow returned an invalid spot row.");
                double x = request.getX() + (Double.parseDouble(fields[1]) + 0.5) * ds;
                double y = request.getY() + (Double.parseDouble(fields[0]) + 0.5) * ds;
                double probability = Double.parseDouble(fields[2]);
                if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(probability)
                        || !region.contains(x, y))
                    continue;
                var ellipse = ROIs.createEllipseROI(x - radius, y - radius, radius * 2, radius * 2, region.getImagePlane());
                var spot = PathObjects.createDetectionObject(ellipse, pathClass);
                spot.getMetadata().put(SPOT_SOURCE, "true");
                spot.getMeasurementList().put("Spotiflow: Probability", probability);
                spot.getMeasurementList().close();
                result.add(spot);
            }
        }
        return result;
    }

    private static List<List<PathObject>> starDist(Job job, ImageData<BufferedImage> image,
                                                   List<Region> regions, Settings s, int channel) throws Exception {
        Class<?> type;
        try {
            type = Class.forName("qupath.ext.stardist.StarDist2D", true,
                    CiDeepLearningExtension.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("Install the QuPath StarDist extension in the Extension Manager.");
        }
        var builder = invoke(type.getMethod("builder", String.class), null, s.model());
        Class<?> b = builder.getClass();
        double size = image.getServer().getPixelCalibration().getAveragedPixelSize().doubleValue();
        invoke(b.getMethod("channels", int[].class), builder, new int[]{channel});
        invoke(b.getMethod("normalizePercentiles", double.class, double.class), builder, 1.0, 99.0);
        invoke(b.getMethod("threshold", double.class), builder, s.threshold());
        if (s.model().toLowerCase(java.util.Locale.ROOT).endsWith(".onnx"))
            invoke(b.getMethod("layout", String.class), builder, "BCHW");
        invoke(b.getMethod("pixelSize", double.class), builder, size * s.downsample());
        invoke(b.getMethod("includeProbability", boolean.class), builder, true);
        invoke(b.getMethod("classify", PathClass.class), builder, segmentationClass(s));
        var filters = new ArrayList<ImageOp>();
        if (s.mean() > 0)
            filters.add(ImageOps.Filters.mean(s.mean()));
        if (s.gaussian() > 0)
            filters.add(ImageOps.Filters.gaussianBlur(s.gaussian()));
        if (!filters.isEmpty())
            invoke(b.getMethod("preprocess", ImageOp[].class), builder, (Object) filters.toArray(ImageOp[]::new));
        if (s.annotations())
            invoke(b.getMethod("createAnnotations"), builder);
        var model = invoke(b.getMethod("build"), builder);
        var detect = type.getMethod("detectObjects", ImageData.class, ROI.class);
        var results = new ArrayList<List<PathObject>>();
        try {
            for (var region : regions) {
                job.check();
                job.log("StarDist region " + (results.size() + 1) + " of " + regions.size() + "…");
                var objects = (List<?>) invoke(detect, model, image, region.roi());
                var retained = objects.stream().map(PathObject.class::cast)
                        .filter(object -> !s.excludeBorder() || !touchesImage(object.getROI(), image)).toList();
                results.add(retained);
            }
        } finally {
            if (model instanceof AutoCloseable closeable)
                closeable.close();
        }
        return results;
    }

    private static Object invoke(java.lang.reflect.Method method, Object receiver, Object... args) throws Exception {
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception exception)
                throw exception;
            if (e.getCause() instanceof Error error)
                throw error;
            throw e;
        }
    }

    private static PathClass segmentationClass(Settings s) {
        return PathClass.fromString(s.usesExpansion() || s.cells() ? "Cells" : "Nuclei");
    }

    private static boolean touchesImage(ROI roi, ImageData<BufferedImage> data) {
        return roi.getBoundsX() <= 0 || roi.getBoundsY() <= 0
                || roi.getBoundsX() + roi.getBoundsWidth() >= data.getServer().getWidth() - 1
                || roi.getBoundsY() + roi.getBoundsHeight() >= data.getServer().getHeight() - 1;
    }
}
