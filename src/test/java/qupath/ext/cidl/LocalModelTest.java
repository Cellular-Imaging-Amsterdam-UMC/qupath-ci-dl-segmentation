package qupath.ext.cidl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class LocalModelTest {
    @TempDir Path temp;

    @Test
    void missingAndEmptyCheckpointsAreUnavailable() throws Exception {
        var checkpoint = temp.resolve("custom.pt");
        assertFalse(Engine.CELLPOSE.available(checkpoint.toString(), false));
        Files.createFile(checkpoint);
        assertFalse(Engine.CELLPOSE.available(checkpoint.toString(), false));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> Engine.CELLPOSE.requireLocalModel(checkpoint.toString(), false)).getMessage().contains("Missing"));
        Files.writeString(checkpoint, "fixture");
        assertEquals(checkpoint.toString(), Engine.CELLPOSE.requireLocalModel(checkpoint.toString(), false));
    }

    @Test
    void modelPackagesNeedConfigurationAndWeights() throws Exception {
        var star = Files.createDirectory(temp.resolve("stardist"));
        Files.writeString(star.resolve("config.json"), "{}");
        assertFalse(Engine.STARDIST.available(star.toString(), false));
        Files.writeString(star.resolve("weights_best.pt"), "fixture");
        assertTrue(Engine.STARDIST.available(star.toString(), false));
        var spots = Files.createDirectory(temp.resolve("spotiflow"));
        Files.writeString(spots.resolve("best.pt"), "fixture");
        assertFalse(Engine.SPOTIFLOW.available(spots.toString(), false));
        Files.writeString(spots.resolve("config.yaml"), "fixture");
        assertTrue(Engine.SPOTIFLOW.available(spots.toString(), false));
    }

    @Test
    void pretrainedLabelsKeepModelIdsAndRetireCellposeAliasesOnly() {
        var nuclei = Engine.CELLPOSE.pretrainedModel("nucleitorch_0", false);
        assertEquals("nuclei", nuclei.id());
        assertEquals("Cellpose 3 · Nuclei", nuclei.label());
        assertEquals("Cellpose 3 · TissueNet", Engine.CELLPOSE.pretrainedModel("tissuenet_cp3", false).label());
        assertEquals("Cellpose-SAM v2 · ViT-L", Engine.CELLPOSE_SAM.pretrainedModel("cpsam_v2", true).label());
        assertEquals("Spotiflow · General", Engine.SPOTIFLOW.pretrainedModel("general", false).label());

        assertNull(Engine.CELLPOSE.pretrainedModel("transformer_cp3", false));
        assertNull(Engine.CELLPOSE_SAM.pretrainedModel("cpsam", true));
        for (var id : java.util.List.of("CP", "general", "cyto_0", "style_choice.npy", "neurips_cellpose_default")) {
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> Engine.CELLPOSE.requireLocalModel(id, false)).getMessage().startsWith("Retired"));
        }
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> Engine.CELLPOSE_SAM.requireLocalModel("cpsam", false)).getMessage().startsWith("Retired"));
    }

    @Test
    void trainingFromScratchRemainsAvailableWhereSupported() {
        assertEquals("", Engine.CELLPOSE.requireLocalModel("", true));
        assertEquals("", Engine.STARDIST.requireLocalModel("", true));
        assertFalse(Engine.CELLPOSE_SAM.available("", true));
    }
}
