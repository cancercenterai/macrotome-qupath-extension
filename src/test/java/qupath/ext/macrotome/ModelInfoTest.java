package qupath.ext.macrotome;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelInfoTest {

    private static final String JSON = """
            {"run": "macrotome-segformer-0.1", "layers": ["tissue", "pen", "quality"], "mpp": 8.0, "tile": 2048,
             "overlap": 512, "margin": 32, "precision": "bfloat16 autocast, CUDA only", "torch": "2.10.0"}""";

    @Test
    void readsTheMetadata() {
        var info = ModelInfo.parse(JSON);
        assertEquals("macrotome-segformer-0.1", info.run());
        assertEquals(List.of("tissue", "pen", "quality"), info.layers());
        assertEquals(8.0, info.mpp());
        assertEquals(2048, info.tile());
        assertEquals(512, info.overlap());
        assertEquals(32, info.margin());
        assertTrue(info.needsCuda());
    }

    @Test
    void filesWithoutAMarginHaveNone() {
        var info = ModelInfo.parse(JSON.replace("\"margin\": 32, ", "").replace("bfloat16 autocast, CUDA only", "float32"));
        assertEquals(0, info.margin());
        assertFalse(info.needsCuda());
    }

    @Test
    void otherLayersAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> ModelInfo.parse(JSON.replace("\"pen\", ", "")));
    }
}
