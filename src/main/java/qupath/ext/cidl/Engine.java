package qupath.ext.cidl;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

enum Engine {
    CELLPOSE("Cellpose 3.x", "cellpose", "CELLPOSE3_LEGACY_LOCAL_MODELS_PATH"),
    CELLPOSE_SAM("Cellpose-SAM 4+", "cellpose-sam", "CELLPOSE_LOCAL_MODELS_PATH"),
    STARDIST("Stardist", "stardist", "CI_DL_STARDIST_MODELS"),
    STARDIST_QP("Stardist-QP", "stardist-qp", "STARDIST_LOCAL_MODELS_PATH"),
    INSTANSEG("InstanSeg", "instanseg", "CI_DL_INSTANSEG_MODELS"),
    SPOTIFLOW("Spotiflow", "spotiflow", "SPOTIFLOW_LOCAL_MODELS_PATH");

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
        return isCellpose() || this == INSTANSEG;
    }

    boolean usesThirdChannel() {
        return this == CELLPOSE_SAM || this == INSTANSEG;
    }

    boolean usesPython(boolean training) {
        return training || this != STARDIST_QP;
    }

    static String defaultPython(String engineId) {
        String value = System.getenv("CI_DL_" + engineId.toUpperCase(Locale.ROOT).replace('-', '_') + "_PYTHON");
        if (value != null) return value;
        String base = System.getenv("QUPATH_BASE");
        if (base != null) {
            var path = Path.of(base, "PythonEnvs", "qupathenv", "python.exe");
            if (Files.isRegularFile(path)) return path.toString();
        }
        return "";
    }

    boolean browsesFolders(boolean training) {
        return this == SPOTIFLOW || this == STARDIST || this == STARDIST_QP && training
                || this == INSTANSEG && !training;
    }

    record PretrainedModel(String id, String label) {}

    private static final Set<String> RETIRED_CELLPOSE3 = Set.of(
            "cytotorch_0", "cyto2torch_0", "size_cytotorch_0.npy", "size_cyto2torch_0.npy",
            "cp", "cpx", "tn1", "tn2", "tn3", "lc1", "lc2", "lc3", "lc4", "style_choice.npy",
            "tissuenet", "livecell", "general", "cyto_0", "nuclei_0", "size_cyto_0.npy", "size_nuclei_0.npy",
            "transformer_cp3");

    List<PretrainedModel> pretrainedModels(boolean training) {
        return switch (this) {
            case CELLPOSE -> List.of(
                    new PretrainedModel("cyto3", "Cellpose 3 · Generalist"),
                    new PretrainedModel("nuclei", "Cellpose 3 · Nuclei"),
                    new PretrainedModel("cyto2_cp3", "Cellpose 3 · Cellpose dataset"),
                    new PretrainedModel("tissuenet_cp3", "Cellpose 3 · TissueNet"),
                    new PretrainedModel("livecell_cp3", "Cellpose 3 · LIVECell"),
                    new PretrainedModel("deepbacs_cp3", "Cellpose 3 · DeepBacs"),
                    new PretrainedModel("yeast_PhC_cp3", "Cellpose 3 · Yeast, phase contrast"),
                    new PretrainedModel("yeast_BF_cp3", "Cellpose 3 · Yeast, brightfield"),
                    new PretrainedModel("bact_phase_cp3", "Cellpose 3 · Bacteria, phase contrast"),
                    new PretrainedModel("bact_fluor_cp3", "Cellpose 3 · Bacteria, fluorescence"));
            case CELLPOSE_SAM -> List.of(
                    new PretrainedModel("cpsam_v2", "Cellpose-SAM v2 · ViT-L"),
                    new PretrainedModel("cpdino", "Cellpose-DINO · ViT-L"),
                    new PretrainedModel("cpdino-vitb", "Cellpose-DINO Compact · ViT-B"));
            case STARDIST -> List.of(
                    new PretrainedModel("SD_Nuclei_Versatile", "StarDist · Versatile nuclei"),
                    new PretrainedModel("SD_Foci_Finn", "StarDist · Finn foci"),
                    new PretrainedModel("SD_Foci_Aggregates", "StarDist · Foci aggregates"));
            case STARDIST_QP -> training ? STARDIST.pretrainedModels(true) : List.of(
                    new PretrainedModel("dsb2018_heavy_augment.pb", "StarDist-QP · Fluorescence nuclei"),
                    new PretrainedModel("he_heavy_augment.pb", "StarDist-QP · H&E nuclei"),
                    new PretrainedModel("aggr.pb", "StarDist-QP · Huntingtin aggregates"),
                    new PretrainedModel("NucleiFoci.pb", "StarDist-QP · DNA repair foci"));
            case INSTANSEG -> training ? List.of() : List.of(
                    new PretrainedModel("single_channel_nuclei", "InstanSeg · Single-channel nuclei"),
                    new PretrainedModel("fluorescence_nuclei_and_cells", "InstanSeg · Fluorescence nuclei and cells"),
                    new PretrainedModel("brightfield_nuclei", "InstanSeg · Brightfield nuclei"));
            case SPOTIFLOW -> List.of(
                    new PretrainedModel("general", "Spotiflow · General"),
                    new PretrainedModel("hybiss", "Spotiflow · HybISS"),
                    new PretrainedModel("fluo_live", "Spotiflow · Live fluorescence"),
                    new PretrainedModel("synth_complex", "Spotiflow · Synthetic complex"));
        };
    }

    List<String> modelPresets(boolean training) {
        return pretrainedModels(training).stream().map(PretrainedModel::id).toList();
    }

    PretrainedModel pretrainedModel(String location, boolean training) {
        if (location.isBlank()) return null;
        // The Cellpose 3 nuclei preset also resolves its legacy checkpoint filename.
        var id = this == CELLPOSE && location.equals("nucleitorch_0") ? "nuclei" : location;
        for (var model : pretrainedModels(training)) {
            if (model.id().equals(id) || modelChoice(model.id(), training).equals(location))
                return model;
        }
        return null;
    }

    private boolean retiredModelId(String id) {
        var normalized = id.toLowerCase(Locale.ROOT);
        return switch (this) {
            case CELLPOSE -> RETIRED_CELLPOSE3.contains(normalized) || normalized.startsWith("neurips_");
            case CELLPOSE_SAM -> normalized.equals("cpsam");
            default -> false;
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
        var path = folder.resolve(name);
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
        if (selection.isEmpty() && training && this != CELLPOSE_SAM) return "";
        if (retiredModelId(selection))
            throw new IllegalArgumentException("Retired " + title + " model: " + selection + ". Choose a current preset.");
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
            if (raw.isAbsolute() && (this == SPOTIFLOW || this == CELLPOSE)) {
                var base = System.getenv("QUPATH_BASE");
                if (base != null && !base.isBlank()) {
                    var root = Path.of(base).toAbsolutePath().normalize();
                    var legacy = root.resolve(this == SPOTIFLOW ? "spotiflow_models" : "cellpose_models");
                    if (raw.normalize().startsWith(legacy)) {
                        var currentDirectory = root.resolve(this == SPOTIFLOW ? "models/spotiflow" : "models/cellpose3");
                        var moved = normalizeModel(currentDirectory.resolve(legacy.relativize(raw.normalize())), training);
                        if (complete(moved, training)) return moved;
                    }
                }
            }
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
            }
        } catch (InvalidPathException error) {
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
            case INSTANSEG -> name.endsWith(".pt") || name.endsWith(".pth");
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
        var root = Path.of(base);
        var directory = root.resolve(switch (this) {
            case CELLPOSE -> "models/cellpose3";
            case CELLPOSE_SAM -> "models/cellpose-sam";
            case STARDIST -> "models/stardist";
            case STARDIST_QP -> "stardist_models";
            case INSTANSEG -> "models/instanseg";
            case SPOTIFLOW -> "models/spotiflow";
        });
        if (this == SPOTIFLOW && !Files.isDirectory(directory)) {
            var legacy = root.resolve("spotiflow_models");
            if (Files.isDirectory(legacy)) return legacy;
        }
        return directory;
    }
}
