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
    void trainingFromScratchRemainsAvailableWhereSupported() {
        assertEquals("", Engine.CELLPOSE.requireLocalModel("", true));
        assertEquals("", Engine.STARDIST.requireLocalModel("", true));
        assertFalse(Engine.CELLPOSE_SAM.available("", true));
    }
}
