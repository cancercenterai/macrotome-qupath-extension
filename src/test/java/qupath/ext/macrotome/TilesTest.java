package qupath.ext.macrotome;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TilesTest {

    /** A model that returns its input's red channel / 255 as k layers, and records the tile sizes it saw. */
    private static final class Echo implements Tiles.TileModel {
        final int k;
        final List<int[]> seen = new ArrayList<>();

        Echo(int k) {
            this.k = k;
        }

        @Override
        public float[] apply(float[] chw, int h, int w) {
            seen.add(new int[]{h, w});
            float[] p = new float[k * h * w];
            for (int c = 0; c < k; c++)
                for (int i = 0; i < h * w; i++)
                    p[c * h * w + i] = chw[i] / 255f;
            return p;
        }
    }

    private static float[] image(int h, int w, long seed) {
        var rnd = new Random(seed);
        float[] x = new float[3 * h * w];
        for (int i = 0; i < x.length; i++)
            x[i] = rnd.nextInt(256);
        return x;
    }

    @Test
    void startsAsThePackage() {
        assertEquals(List.of(0), Tiles.starts(2048, 2048, 512));
        // sorted(set(range(0, n - tile, tile - overlap)) | {n - tile})
        assertEquals(List.of(0, 1536, 2952), Tiles.starts(5000, 2048, 512));
        assertEquals(List.of(0, 1), Tiles.starts(2049, 2048, 512));
    }

    @Test
    void rampRisesOnSidesWithANeighbour() {
        float[] r = Tiles.ramp(8, 2, true, false);
        assertArrayEquals(new float[]{0.25f, 0.75f, 1, 1, 1, 1, 1, 1}, r);
        r = Tiles.ramp(8, 2, false, true);
        assertArrayEquals(new float[]{1, 1, 1, 1, 1, 1, 0.75f, 0.25f}, r);
    }

    @Test
    void marginsOnImageEdgesThenWhiteToMultiplesOf32() throws Exception {
        int h = 200, w = 330;
        float[] img = image(h, w, 1);
        var model = new Echo(3);
        float[] p = Tiles.run(model, img, h, w, 0, 0, h, w, 3, 32, true, true, true, true);
        // 32 + 200 + 32 = 264 -> 288; 32 + 330 + 32 = 394 -> 416, as the package pads
        assertArrayEquals(new int[]{288, 416}, model.seen.get(0));
        for (int i = 0; i < h * w; i++)
            assertEquals(img[i] / 255f, p[i]);
        model.seen.clear();
        Tiles.run(model, img, h, w, 0, 0, h, w, 3, 32, false, true, false, false);
        assertArrayEquals(new int[]{224, 384}, model.seen.get(0));  // 200 -> 224; 32 + 330 = 362 -> 384
    }

    @Test
    void modelSeesWhiteOutsideTheImage() throws Exception {
        int h = 40, w = 40;
        float[] img = new float[3 * h * w];  // black
        float[][] seen = new float[1][];
        Tiles.run((chw, th, tw) -> {
            seen[0] = chw;
            return new float[3 * th * tw];
        }, img, h, w, 0, 0, h, w, 3, 32, true, true, true, true);
        int pw = 32 + 40 + 56;  // 32 + 40 + 32 = 104 -> 128
        assertEquals(255f, seen[0][0]);
        assertEquals(255f, seen[0][31 * pw + 31]);
        assertEquals(0f, seen[0][32 * pw + 32]);
        assertEquals(0f, seen[0][71 * pw + 71]);
        assertEquals(255f, seen[0][72 * pw + 72]);
    }

    @Test
    void blendedTilesGiveBackTheImage() throws Exception {
        int h = 300, w = 260, tile = 128, overlap = 32;
        float[] img = image(h, w, 2);
        int[] calls = new int[2];
        float[] p = Tiles.predict(new Echo(2), img, h, w, 2, tile, overlap, 32, (done, total) -> {
            calls[0] = done;
            calls[1] = total;
        });
        for (int i = 0; i < h * w; i++) {
            assertEquals(img[i] / 255f, p[i], 1e-6f);
            assertEquals(img[i] / 255f, p[h * w + i], 1e-6f);
        }
        int n = Tiles.starts(h, tile, overlap).size() * Tiles.starts(w, tile, overlap).size();
        assertArrayEquals(new int[]{n, n}, calls);
    }

    @Test
    void wrongOutputSizeIsAnError() {
        assertThrows(IllegalStateException.class, () -> Tiles.run((chw, h, w) -> new float[1], new float[3 * 32 * 32],
                32, 32, 0, 0, 32, 32, 3, 0, true, true, true, true));
    }

    @Test
    void penWinsOverTissueAndQuality() {
        int n = 4;
        float[] p = {
                0.9f, 0.9f, 0.1f, 0.9f,   // tissue
                0.9f, 0.1f, 0.1f, 0.1f,   // pen
                0.9f, 0.1f, 0.9f, 0.9f};  // quality
        assertArrayEquals(new byte[]{2, 1, 4, 5}, Tiles.labels(p, n, 0.5f));
        assertEquals(2, Tiles.count(new byte[]{1, 5, 4}, 1));
    }
}
