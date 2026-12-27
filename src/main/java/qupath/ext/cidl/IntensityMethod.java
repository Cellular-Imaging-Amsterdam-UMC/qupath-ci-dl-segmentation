package qupath.ext.cidl;

import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.PixelType;
import qupath.lib.objects.PathObject;

import java.util.List;

enum IntensityMethod {
    AUTO("Automatic"), QUPATH("QuPath"), PYTHON("Python"), HISTOGRAM("Fast histogram");

    static final int MIN_CELLS = 1024;
    static final String LABEL = "Intensity measurement method";
    static final String HELP = "Automatic uses Python from " + MIN_CELLS
            + " cells on 8-bit images and Fast histogram from 256 objects on 16-bit images at full resolution."
            + " Fast histogram uses the same masks and all six statistics. Unsupported inputs and shape use QuPath.";
    private final String label;

    IntensityMethod(String label) { this.label = label; }

    boolean usePython(ImageServer<?> server, List<PathObject> objects, double downsample) {
        if (this == QUPATH || this == HISTOGRAM) return false;
        if (this == AUTO && (objects.size() < MIN_CELLS || !objects.getFirst().isCell()
                || server.getPixelType()!=PixelType.UINT8)) return false;
        return supported(server,objects,downsample);
    }

    boolean useHistogram(ImageServer<?> server,List<PathObject> objects,double downsample){
        if(this != HISTOGRAM && !(this==AUTO && server.getPixelType()==PixelType.UINT16 && objects.size()>=256))
            return false;
        return supported(server,objects,downsample);
    }

    private static boolean supported(ImageServer<?> server,List<PathObject> objects,double downsample){
        if (objects.isEmpty() || downsample != 1
                || Boolean.getBoolean("OBJECT_MEASUREMENTS_USE_LEGACY_NAMES")) return false;
        var type = server.getPixelType();
        boolean cells = objects.getFirst().isCell();
        if (type != PixelType.UINT8 && type != PixelType.UINT16) return false;
        if (server.getMetadata().getChannels().stream().map(c -> c.getName()).distinct().count() != server.nChannels())
            return false;
        return objects.stream().allMatch(o -> o.isDetection() && o.isCell() == cells
                && o.getROI().isArea() && o.getROI().getBoundsWidth() <= PythonIntensity.TILE
                && o.getROI().getBoundsHeight() <= PythonIntensity.TILE);
    }

    @Override public String toString() { return label; }
}
