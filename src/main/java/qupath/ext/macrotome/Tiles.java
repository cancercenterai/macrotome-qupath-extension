package qupath.ext.macrotome;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

/**
 * Tiling, padding, blending and labels as the macrotome Python package does them, without QuPath or DJL types.
 */
final class Tiles {

    /** A model on one padded tile: planar float RGB {@code (3, h, w)} in 0..255 in, {@code (k, h, w)} out. */
    @FunctionalInterface
    interface TileModel {
        float[] apply(float[] chw, int h, int w) throws Exception;
    }

    /** Called after each tile with the number of tiles done and the total. */
    @FunctionalInterface
    interface Progress {
        void update(int done, int total);
    }

    private Tiles() {
    }

    /** Planar float RGB {@code (3, H, W)} in 0..255 from {@code (H, W, 3)} bytes of {@code n} pixels. */
    static float[] toCHW(byte[] hwc, int n) {
        float[] x = new float[3 * n];
        for (int i = 0; i < n; i++) {
            x[i] = hwc[3 * i] & 0xff;
            x[n + i] = hwc[3 * i + 1] & 0xff;
            x[2 * n + i] = hwc[3 * i + 2] & 0xff;
        }
        return x;
    }

    static List<Integer> starts(int n, int tile, int overlap) {
        if (n <= tile)
            return List.of(0);
        var s = new TreeSet<Integer>();
        for (int v = 0; v < n - tile; v += tile - overlap)
            s.add(v);
        s.add(n - tile);
        return new ArrayList<>(s);
    }

    /** 1-D blending weight of a tile: rises over {@code overlap} pixels on the sides that have a neighbour. */
    static float[] ramp(int n, int overlap, boolean start, boolean end) {
        float[] r = new float[n];
        Arrays.fill(r, 1f);
        int k = Math.min(overlap, n >> 1);
        for (int i = 0; i < k; i++) {
            float v = (i + 0.5f) / k;
            if (start)
                r[i] = v;
            if (end)
                r[n - 1 - i] = v;
        }
        return r;
    }

    /**
     * Probabilities {@code (k, th, tw)} of the tile at {@code (y0, x0)} of a {@code (3, h, w)} image. Each side of the
     * tile that is an edge of the image gets {@code margin} px of white, then white up to a multiple of 32.
     */
    static float[] run(TileModel model, float[] img, int h, int w, int y0, int x0, int th, int tw, int k, int margin,
                       boolean top, boolean left, boolean bottom, boolean right) throws Exception {
        int pt = top ? margin : 0, pl = left ? margin : 0, pb = bottom ? margin : 0, pr = right ? margin : 0;
        pb += Math.floorMod(-(th + pt + pb), 32);
        pr += Math.floorMod(-(tw + pl + pr), 32);
        int ph = pt + th + pb, pw = pl + tw + pr;
        float[] x = new float[3 * ph * pw];
        Arrays.fill(x, 255f);
        for (int c = 0; c < 3; c++)
            for (int y = 0; y < th; y++)
                System.arraycopy(img, c * h * w + (y0 + y) * w + x0, x, c * ph * pw + (pt + y) * pw + pl, tw);
        float[] p = model.apply(x, ph, pw);
        if (p.length != k * ph * pw)
            throw new IllegalStateException("the model returned " + p.length + " values, expected " + k * ph * pw);
        float[] crop = new float[k * th * tw];
        for (int c = 0; c < k; c++)
            for (int y = 0; y < th; y++)
                System.arraycopy(p, c * ph * pw + (pt + y) * pw + pl, crop, c * th * tw + y * tw, tw);
        return crop;
    }

    /** {@code (k, h, w)} probabilities: one pass up to tile² pixels, else overlapping tiles blended linearly. */
    static float[] predict(TileModel model, float[] img, int h, int w, int k, int tile, int overlap, int margin,
                           Progress progress) throws Exception {
        if ((long) h * w <= (long) tile * tile) {
            float[] p = run(model, img, h, w, 0, 0, h, w, k, margin, true, true, true, true);
            if (progress != null)
                progress.update(1, 1);
            return p;
        }
        List<Integer> ys = starts(h, tile, overlap), xs = starts(w, tile, overlap);
        int n = h * w, total = ys.size() * xs.size(), done = 0;
        float[] out = new float[k * n];
        float[] weight = new float[n];
        for (int y0 : ys) {
            for (int x0 : xs) {
                if (Thread.interrupted())
                    throw new InterruptedException("cancelled after " + done + " of " + total + " tiles");
                int th = Math.min(tile, h - y0), tw = Math.min(tile, w - x0);
                float[] p = run(model, img, h, w, y0, x0, th, tw, k, margin,
                        y0 == 0, x0 == 0, y0 + th >= h, x0 + tw >= w);
                float[] ry = ramp(th, overlap, y0 > 0, y0 + th < h);
                float[] rx = ramp(tw, overlap, x0 > 0, x0 + tw < w);
                for (int y = 0; y < th; y++) {
                    for (int x = 0; x < tw; x++) {
                        float wt = ry[y] * rx[x];  // float32 at every step, as numpy does
                        int i = (y0 + y) * w + x0 + x;
                        for (int c = 0; c < k; c++)
                            out[c * n + i] += p[c * th * tw + y * tw + x] * wt;
                        weight[i] += wt;
                    }
                }
                if (progress != null)
                    progress.update(++done, total);
            }
        }
        for (int i = 0; i < n; i++) {
            float t = Math.max(weight[i], 1e-6f);
            for (int c = 0; c < k; c++)
                out[c * n + i] /= t;
        }
        return out;
    }

    /** Label bits (tissue 1, pen 2, quality 4) from {@code (tissue, pen, quality, ...)} probabilities; pen wins. */
    static byte[] labels(float[] p, int n, float threshold) {
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            if (p[n + i] >= threshold) {
                out[i] = 2;
                continue;
            }
            int v = 0;
            if (p[i] >= threshold)
                v |= 1;
            if (p[2 * n + i] >= threshold)
                v |= 4;
            out[i] = (byte) v;
        }
        return out;
    }

    static float[] mask(byte[] labels, int bit) {
        float[] m = new float[labels.length];
        for (int i = 0; i < m.length; i++)
            m[i] = (labels[i] & bit) != 0 ? 1f : 0f;
        return m;
    }

    static long count(byte[] labels, int bit) {
        long s = 0;
        for (byte b : labels)
            if ((b & bit) != 0)
                s++;
        return s;
    }
}
