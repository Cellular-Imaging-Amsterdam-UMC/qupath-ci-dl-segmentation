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
    static final double DEFAULT_MAX_CELL_SIZE_RATIO = 3.0;
    static final String MAX_CELL_SIZE_LABEL = "Maximum cell size (× nucleus)";
    static final String MAX_CELL_SIZE_TOOLTIP = "Limit expansion to this linear scale of the nucleus outline. "
            + "For example, 3 allows up to three times the width and height of the nucleus.";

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

    static double maxCellSizeRatio(Double ratio) {
        if (ratio == null)
            return DEFAULT_MAX_CELL_SIZE_RATIO;
        if (!Double.isFinite(ratio) || ratio <= 1)
            throw new IllegalArgumentException(MAX_CELL_SIZE_LABEL + " must be a finite number greater than 1.");
        return ratio;
    }

    static double parseMaxCellSizeRatio(String text) {
        if (text.isBlank())
            return DEFAULT_MAX_CELL_SIZE_RATIO;
        double value;
        try {
            value = Double.parseDouble(text.strip());
        } catch (NumberFormatException error) {
            value = Double.NaN;
        }
        return maxCellSizeRatio(value);
    }

    static Geometry expand(Geometry nucleus, double distance, String unit, double maxCellSizeRatio, PixelCalibration calibration) {
        if (!"um".equals(unit))
            return CellTools.estimateCellBoundary(nucleus, distance, maxCellSizeRatio);
        double x = calibration.getPixelWidthMicrons(), y = calibration.getPixelHeightMicrons();
        var physical = AffineTransformation.scaleInstance(x, y).transform(nucleus);
        var expanded = CellTools.estimateCellBoundary(physical, distance, maxCellSizeRatio);
        return AffineTransformation.scaleInstance(1 / x, 1 / y).transform(expanded);
    }

    private ExpansionCalibration() {}
}
