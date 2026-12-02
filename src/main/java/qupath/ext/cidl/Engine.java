package qupath.ext.cidl;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

enum Engine {
    CELLPOSE("Cellpose 3.x", "cellpose", "CELLPOSE3_LEGACY_LOCAL_MODELS_PATH"),
    CELLPOSE_SAM("Cellpose-SAM 4+", "cellpose-sam", "CELLPOSE_LOCAL_MODELS_PATH"),
    STARDIST("Stardist", "stardist", "CI_DL_STARDIST_MODELS"),
    STARDIST_QP("Stardist-QP", "stardist-qp", "STARDIST_LOCAL_MODELS_PATH"),
    INSTANSEG("InstanSeg", "instanseg", "CI_DL_INSTANSEG_MODELS"),
    SPOTIFLOW("Spotiflow", "spotiflow", "SPOTIFLOW_LOCAL_MODELS_PATH"),
    CELLSAM("CellSAM", "cellsam", "CI_DL_CELLSAM_MODELS");

    final String title;
    final String id;
    final String modelEnvironment;

    Engine(String title, String id, String modelEnvironment) {
        this.title = title;
        this.id = id;
        this.modelEnvironment = modelEnvironment;
    }

    boolean isCellpose() {
        return this == CELLPOSE || this == CELLPOSE_SAM;
    }

    boolean usesSecondaryChannel() {
        return isCellpose() || this == INSTANSEG || this == CELLSAM;
    }

    boolean usesThirdChannel() {
        return this == CELLPOSE_SAM || this == INSTANSEG || this == CELLSAM;
    }

    boolean usesPython(boolean training) {
        return training || this != STARDIST_QP;
    }

    boolean browsesFolders(boolean training) {
        return this == SPOTIFLOW || this == STARDIST || this == STARDIST_QP && training
                || this == INSTANSEG && !training;
    }

    List<String> modelPresets(boolean training) {
        return switch (this) {
            case CELLPOSE -> List.of("cyto3", "nuclei", "transformer_cp3");
            case CELLPOSE_SAM -> List.of("cpsam_v2", "cpsam", "cpdino", "cpdino-vitb");
            case STARDIST -> List.of("SD_Nuclei_Versatile", "SD_Foci_Finn", "SD_Foci_Aggregates");
            case STARDIST_QP -> training ? STARDIST.modelPresets(true)
                    : List.of("dsb2018_heavy_augment.pb", "he_heavy_augment.pb");
            case INSTANSEG -> training ? List.of()
                    : List.of("single_channel_nuclei", "fluorescence_nuclei_and_cells", "brightfield_nuclei");
            case SPOTIFLOW -> List.of("general", "hybiss", "fluo_live", "synth_complex");
            case CELLSAM -> List.of("cellsam_general", "cellsam_extra");
        };
    }

    String defaultModel(boolean training) {
        if (training && this != CELLPOSE_SAM)
            return "";
        return modelChoice(modelPresets(training).getFirst(), training);
    }

    String modelChoice(String name, boolean training) {
        var folder = modelDirectory(training);
        if (folder == null)
            return name;
        var path = folder.resolve(this == CELLSAM ? name + ".pt" : name);
        if (Files.exists(path))
            return path.toString();
        if (this == SPOTIFLOW && Files.isDirectory(folder.resolve("models").resolve(name)))
            return folder.resolve("models").resolve(name).toString();
        if (this == CELLPOSE && name.equals("nuclei") && Files.isRegularFile(folder.resolve("nucleitorch_0")))
            return folder.resolve("nucleitorch_0").toString();
        return name;
    }

    String requireLocalModel(String value, boolean training) {
        var selection = Objects.toString(value, "").strip();
        if (selection.isEmpty() && training && this != CELLPOSE_SAM && this != CELLSAM) return "";
        var path = localModel(selection, training);
        if (path == null)
            throw new IllegalArgumentException("Missing " + title + " model"
                    + (selection.isEmpty() ? "." : ": " + selection + ".") + " Choose downloaded model files.");
        if (this == STARDIST_QP && !training) {
            try {
                Class.forName("qupath.ext.stardist.StarDist2D", false, Engine.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError error) {
                throw new IllegalArgumentException("StarDist-QP requires the QuPath StarDist extension.", error);
            }
        }
        return path.toAbsolutePath().normalize().toString();
    }

    boolean available(String value, boolean training) {
        try {
            requireLocalModel(value, training);
            return true;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private Path localModel(String selection, boolean training) {
        if (selection.isEmpty()) return null;
        try {
            var raw = Path.of(selection);
            var candidate = normalizeModel(raw, training);
            if (complete(candidate, training)) return candidate;
            if (raw.isAbsolute() || raw.getNameCount() != 1) return null;
            candidate = normalizeModel(Path.of(modelChoice(selection, training)), training);
            if (complete(candidate, training)) return candidate;
            var home = Path.of(System.getProperty("user.home"));
            if (isCellpose()) {
                var filename = this == CELLPOSE && selection.equals("nuclei") ? "nucleitorch_0" : selection;
                var cache = home.resolve(".cellpose/models").resolve(filename);
                if (complete(cache, training)) return cache;
            } else if (this == SPOTIFLOW) {
                var configured = System.getenv("SPOTIFLOW_CACHE_DIR");
                if (configured != null && !configured.isBlank()) {
                    var root = Path.of(configured);
                    for (var model : List.of(root.resolve(selection), root.resolve("models").resolve(selection)))
                        if (complete(model, training)) return model;
                }
                var cache = home.resolve(".spotiflow/models").resolve(selection);
                if (complete(cache, training)) return cache;
            } else if (this == CELLSAM && modelPresets(false).contains(selection)) {
                var cache = home.resolve(".deepcell/models");
                if (Files.isDirectory(cache)) {
                    try (var versions = Files.newDirectoryStream(cache, "cellsam_v*")) {
                        for (var directory : versions) {
                            var weights = directory.resolve(selection + ".pt");
                            if (complete(weights, training)) return weights;
                        }
                    }
                }
            }
        } catch (InvalidPathException | IOException error) {
            return null;
        }
        return null;
    }

    Path normalizeModel(Path path, boolean training) {
        if (this == STARDIST_QP && !training && Files.isDirectory(path)) return path.resolve("model.onnx");
        if (this == INSTANSEG && training) {
            if (Files.isDirectory(path)) return path.resolve("weights.pt");
            if (path.getFileName() != null && "instanseg.pt".equalsIgnoreCase(path.getFileName().toString()))
                return path.resolveSibling("weights.pt");
        }
        return path;
    }

    boolean complete(Path path, boolean training) {
        if (this == STARDIST || (this == STARDIST_QP && training)) {
            if (!nonEmpty(path.resolve("config.json"))) return false;
            try (var weights = Files.newDirectoryStream(path, "*.pt")) {
                for (var file : weights)
                    if (nonEmpty(file)) return true;
            } catch (IOException ignored) {
                return false;
            }
            return false;
        }
        if (this == SPOTIFLOW) return nonEmpty(path.resolve("config.yaml")) && nonEmpty(path.resolve("best.pt"));
        if (this == INSTANSEG && !training && Files.isDirectory(path)) return nonEmpty(path.resolve("instanseg.pt"));
        if (!nonEmpty(path)) return false;
        var name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return switch (this) {
            case STARDIST_QP -> name.endsWith(".pb") || name.endsWith(".onnx");
            case CELLSAM, INSTANSEG -> name.endsWith(".pt") || name.endsWith(".pth");
            default -> true;
        };
    }

    static boolean nonEmpty(Path file) {
        try {
            return file != null && Files.isRegularFile(file) && Files.size(file) > 0;
        } catch (IOException error) {
            return false;
        }
    }

    Path modelDirectory(boolean training) {
        if (this == STARDIST_QP && training)
            return STARDIST.modelDirectory(true);
        String configured = System.getenv(modelEnvironment);
        if (configured == null && this == CELLPOSE)
            configured = System.getenv("CELLPOSE_LOCAL_MODELS_PATH");
        if (configured != null && !configured.isBlank())
            return Path.of(configured);
        String base = System.getenv("QUPATH_BASE");
        if (base == null || base.isBlank())
            return null;
        return Path.of(base).resolve(switch (this) {
            case CELLPOSE -> "models/cellpose3";
            case CELLPOSE_SAM -> "models/cellpose-sam";
            case STARDIST -> "models/stardist";
            case STARDIST_QP -> "stardist_models";
            case INSTANSEG -> "models/instanseg";
            case SPOTIFLOW -> "spotiflow_models";
            case CELLSAM -> "models/cellsam";
        });
    }
}
