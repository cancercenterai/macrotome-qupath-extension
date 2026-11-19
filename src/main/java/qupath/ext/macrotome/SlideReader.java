package qupath.ext.macrotome;

import org.bytedeco.opencv.global.opencv_core;
import org.bytedeco.opencv.global.opencv_imgproc;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Size;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.ImageServerMetadata.ImageResolutionLevel;
import qupath.lib.regions.RegionRequest;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.Arrays;

/** Reads a whole image at a given resolution as the macrotome Python package reads a slide. */
final class SlideReader {

    static final int READ_TILE = 4096;  // level pixels per side of one readRegion call
    static final long WHOLE_LEVEL_PX = 1L << 28;  // larger levels are resampled in strips, as the Python package does
    static final int STRIP_ROWS = 512;

    private SlideReader() {
    }

    /**
     * RGB bytes {@code (H, W, 3)} of the whole image at {@code outW} x {@code outH}: the coarsest pyramid level at
     * least as fine as the output, resampled with OpenCV (area averaging when shrinking, bilinear when enlarging).
     * {@code base} is the µm/px of level 0, {@code mpp} the output's.
     */
    static byte[] readAt(ImageServer<BufferedImage> server, double base, double mpp, int outW, int outH)
            throws IOException, InterruptedException {
        ImageResolutionLevel level = server.getMetadata().getLevel(0);
        double best = -1;
        for (int i = 0; i < server.nResolutions(); i++) {
            ImageResolutionLevel lv = server.getMetadata().getLevel(i);
            double m = base * server.getWidth() / lv.getWidth();
            if (m <= mpp * 1.001 && m > best) {
                level = lv;
                best = m;
            }
        }
        int lw = level.getWidth(), lh = level.getHeight();
        int interp = outW < lw ? opencv_imgproc.INTER_AREA : opencv_imgproc.INTER_LINEAR;
        if ((long) lw * lh <= WHOLE_LEVEL_PX)
            return resize(readRows(server, level, 0, lh), lw, lh, outW, outH, interp);
        byte[] out = new byte[3 * outW * outH];
        double fy = (double) lh / outH;
        for (int r0 = 0; r0 < outH; r0 += STRIP_ROWS) {
            int r1 = Math.min(r0 + STRIP_ROWS, outH);
            int s0 = (int) Math.floor(r0 * fy), s1 = (int) Math.min(Math.ceil(r1 * fy), lh);
            byte[] strip = resize(readRows(server, level, s0, s1), lw, s1 - s0, outW, r1 - r0, interp);
            System.arraycopy(strip, 0, out, 3 * r0 * outW, strip.length);
        }
        return out;
    }

    /** Rows {@code s0} to {@code s1} of a pyramid level as RGB bytes, not resampled; transparent pixels are white. */
    static byte[] readRows(ImageServer<BufferedImage> server, ImageResolutionLevel level, int s0, int s1)
            throws IOException, InterruptedException {
        double ds = level.getDownsample();
        int lw = level.getWidth(), rows = s1 - s0;
        byte[] out = new byte[3 * lw * rows];
        Arrays.fill(out, (byte) 0xff);
        for (int r0 = 0; r0 < rows; r0 += READ_TILE) {
            int r1 = Math.min(r0 + READ_TILE, rows);
            int y = (int) Math.round((s0 + r0) * ds);
            int h = (int) Math.min(Math.round((r1 - r0) * ds), server.getHeight() - y);
            for (int c0 = 0; c0 < lw; c0 += READ_TILE) {
                if (Thread.interrupted())
                    throw new InterruptedException("cancelled while reading the image");
                int c1 = Math.min(c0 + READ_TILE, lw);
                int x = (int) Math.round(c0 * ds);
                int w = (int) Math.min(Math.round((c1 - c0) * ds), server.getWidth() - x);
                BufferedImage img = server.readRegion(RegionRequest.createInstance(server.getPath(), ds, x, y, w, h));
                int iw = Math.min(img.getWidth(), c1 - c0), ih = Math.min(img.getHeight(), r1 - r0);
                int[] argb = img.getRGB(0, 0, iw, ih, null, 0, iw);
                boolean alpha = img.getColorModel().hasAlpha();
                for (int r = 0; r < ih; r++) {
                    for (int c = 0; c < iw; c++) {
                        int p = argb[r * iw + c];
                        if (alpha && (p >>> 24) == 0)
                            continue;
                        int o = 3 * ((r0 + r) * lw + c0 + c);
                        out[o] = (byte) (p >> 16);
                        out[o + 1] = (byte) (p >> 8);
                        out[o + 2] = (byte) p;
                    }
                }
            }
        }
        return out;
    }

    static byte[] resize(byte[] src, int w, int h, int outW, int outH, int interp) {
        if (w == outW && h == outH)
            return src;
        try (Mat a = new Mat(h, w, opencv_core.CV_8UC3); Mat b = new Mat()) {
            a.data().put(src, 0, src.length);
            opencv_imgproc.resize(a, b, new Size(outW, outH), 0, 0, interp);
            byte[] out = new byte[3 * outW * outH];
            b.data().get(out);
            return out;
        }
    }
}
