package qupath.ext.cidl;

import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.util.AffineTransformation;
import qupath.lib.images.servers.PixelCalibration;
import qupath.lib.objects.CellTools;
import java.util.Locale;

/** Physical distances for 2D cell expansion. */
final class ExpansionCalibration {
    static final double MIN_XY_UM = 0.001;
    static final double MAX_XY_UM = 2.0;

    static void validate(PixelCalibration calibration, String image) {
        double x = calibration.getPixelWidthMicrons();
        double y = calibration.getPixelHeightMicrons();
        if (!calibration.hasPixelSizeMicrons() || !valid(x) || !valid(y)) {
            throw new IllegalArgumentException(String.format(Locale.ROOT,
                    "%s: missing or implausible X/Y calibration (X=%s %s, Y=%s %s). Cell expansion requires both dimensions within %.3f–%.1f µm/pixel. Correct them in CI Tools → Calibration.",
                    image, calibration.getPixelWidth(), calibration.getPixelWidthUnit(),
                    calibration.getPixelHeight(), calibration.getPixelHeightUnit(), MIN_XY_UM, MAX_XY_UM));
        }
    }

    private static boolean valid(double value) {
        return Double.isFinite(value) && value >= MIN_XY_UM && value <= MAX_XY_UM;
    }

    static Geometry expand(Geometry nucleus, double distance, String unit, PixelCalibration calibration) {
        if (!"um".equals(unit))
            return CellTools.estimateCellBoundary(nucleus, distance, 1.5);
        double x = calibration.getPixelWidthMicrons(), y = calibration.getPixelHeightMicrons();
        var physical = AffineTransformation.scaleInstance(x, y).transform(nucleus);
        var expanded = CellTools.estimateCellBoundary(physical, distance, 1.5);
        return AffineTransformation.scaleInstance(1 / x, 1 / y).transform(expanded);
    }

    private ExpansionCalibration() {}
}
