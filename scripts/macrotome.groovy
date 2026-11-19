/*
 * macrotome: tissue, pen and quality annotations of the open whole-slide image.
 *
 * Runs the macrotome SegFormer exported as TorchScript through Deep Java Library (DJL), the way the Python package
 * does: the slide is read at 8 µm/px, cut into 2048 px tiles overlapping by 512 px, each padded with white (a margin
 * on sides that are image edges, then up to a multiple of 32), and the tiles are blended with linear weights across
 * the overlap. Pen wins over tissue and quality. Tile size, overlap, margin, resolution and layer names are read from
 * the model file.
 *
 * Model files:
 *   segformer.torchscript.pt       float32, CPU or GPU (use this one on a Mac)
 *   segformer.torchscript-bf16.pt  bfloat16 as the published scores, needs a CUDA GPU
 *   segformer_b0.torchscript*.pt   SegFormer fast, the same two forms, about twice as fast on a CPU
 *
 * Script editor: set `model` below and run. Headless:
 *   QuPath script -i slide.svs -a model=segformer.torchscript.pt [-a geojson=out.geojson] [-a labels=out.png] macrotome.groovy
 *
 * Annotations made by an earlier run are replaced. The first run downloads the PyTorch engine (a few hundred MB).
 */

import ai.djl.Device
import ai.djl.inference.Predictor
import ai.djl.ndarray.NDArray
import ai.djl.ndarray.NDList
import ai.djl.ndarray.NDManager
import ai.djl.ndarray.types.Shape
import ai.djl.repository.zoo.Criteria
import ai.djl.translate.NoopTranslator
import groovy.transform.CompileStatic
import org.bytedeco.opencv.global.opencv_core
import org.bytedeco.opencv.global.opencv_imgproc
import org.bytedeco.opencv.opencv_core.Mat
import org.bytedeco.opencv.opencv_core.Size
import qupath.ext.djl.DjlTools
import qupath.lib.analysis.images.ContourTracing
import qupath.lib.analysis.images.SimpleImages
import qupath.lib.common.ColorTools
import qupath.lib.images.servers.ImageServer
import qupath.lib.images.servers.ImageServerMetadata.ImageResolutionLevel
import qupath.lib.io.GsonTools
import qupath.lib.objects.PathObjects
import qupath.lib.regions.RegionRequest
import qupath.lib.roi.GeometryTools
import qupath.lib.roi.RoiTools

import javax.imageio.ImageIO
import java.awt.image.BufferedImage
import java.nio.file.Paths

def settings = [
        model    : '',     // path to segformer.torchscript.pt or segformer.torchscript-bf16.pt
        device   : '',     // cpu, gpu or mps; empty: the GPU when DJL finds one, else the CPU
        tile     : '',     // tile side in px; empty: the model's (2048). mps on 16 GB runs out of memory at 2048, use 1024
        threshold: '0.5',
        baseMpp  : '',     // level-0 µm/px when the image does not say
        geojson  : '',     // also write the annotations to this GeoJSON file
        labels   : '',     // also write the label bits (tissue 1, pen 2, quality 4) at the model's resolution as PNG
        image    : '',     // also write the image the model saw as PNG
]
if (binding.hasVariable('args')) {
    for (String a in args) {
        def kv = a.split('=', 2)
        if (kv.length != 2 || !settings.containsKey(kv[0]))
            throw new IllegalArgumentException("unknown argument '$a'; expected key=value with a key of ${settings.keySet()}")
        settings[kv[0]] = kv[1]
    }
}
if (!settings.model)
    throw new IllegalArgumentException('set model to the path of segformer.torchscript.pt')

def LAYERS = [tissue: [1, ColorTools.packRGB(0, 150, 210)],
              pen: [2, ColorTools.packRGB(200, 0, 170)],
              quality: [4, ColorTools.packRGB(245, 140, 0)]]

def server = getCurrentServer()
if (server == null)
    throw new IllegalStateException('no image is open')

def engine = DjlTools.getEngine('PyTorch', true)
Device device = settings.device ? Device.fromName(settings.device) : engine.defaultDevice()
def model = Criteria.builder().setTypes(NDList, NDList).optModelPath(Paths.get(settings.model)).optEngine('PyTorch')
        .optDevice(device).optOption('extraFiles', 'macrotome.json').optOption('mapLocation', 'true')
        .optTranslator(new NoopTranslator()).build().loadModel()
Map meta = GsonTools.getInstance().fromJson(model.getProperty('macrotome.json'), Map)
if (meta.precision.contains('CUDA') && !device.isGpu())
    throw new IllegalArgumentException("${settings.model} needs a CUDA GPU; use segformer.torchscript.pt on $device")
List<String> names = meta.layers
if (names.take(3) != ['tissue', 'pen', 'quality'])
    throw new IllegalArgumentException("layers ${names}: expected tissue, pen, quality")

int tile = settings.tile ? settings.tile as int : meta.tile as int, overlap = meta.overlap as int
int margin = (meta.margin ?: 0) as int  // files exported before the margin have none
if (tile <= overlap)
    throw new IllegalArgumentException("tile must be larger than the overlap of $overlap px")

double mpp = meta.mpp as double
// the pixel width, as the package (NDPI pixels are not square); Groovy's NaN > 0 is true, hence isNaN
double base = settings.baseMpp ? settings.baseMpp as double : server.pixelCalibration.pixelWidthMicrons
if (Double.isNaN(base) || base <= 0)
    throw new IllegalArgumentException('the image has no pixel size; set baseMpp')
if (base > mpp * 1.001)
    println String.format('WARNING: the image has %.2f µm/px, coarser than the model\'s %.1f, and is enlarged; ' +
            'is it a macro or label image?', base, mpp)
def request = RegionRequest.createInstance(server.path, mpp / base, 0, 0, server.width, server.height)
// output size as Python's round() (half to even)
int w = Math.max(1, Math.rint(server.width * base / mpp) as int)
int h = Math.max(1, Math.rint(server.height * base / mpp) as int)

long t0 = System.nanoTime()
byte[] rgb = Tiles.readAt(server, base, mpp, w, h)
long t1 = System.nanoTime()
float[] probs
def predictor = model.newPredictor()
try {
    probs = Tiles.predict(predictor, model.NDManager, Tiles.toCHW(rgb, w * h), h, w, names.size(), tile, overlap,
            margin)
} finally {
    predictor.close()
    model.close()
}
long t2 = System.nanoTime()
byte[] labels = Tiles.labels(probs, h * w, settings.threshold as float)

def old = getAnnotationObjects().findAll { it.name?.startsWith('macrotome') && it.pathClass?.name in LAYERS.keySet() }
removeObjects(old, true)
def made = []
double px = request.downsample * request.downsample
LAYERS.each { String name, List v ->
    def mask = Tiles.mask(labels, v[0] as int)
    def geom = ContourTracing.createTracedGeometry(SimpleImages.createFloatImage(mask, w, h), 0.5, 1.5, request)
    if (geom.isEmpty())
        return
    // pieces and holes under 9 px (a 3x3 square) are left out, as the Python package's GeoJSON does
    def roi = RoiTools.removeSmallPieces(GeometryTools.geometryToROI(geom, request.imagePlane), 9 * px, 9 * px)
    if (roi.isEmpty())
        return
    def obj = PathObjects.createAnnotationObject(roi, getPathClass(name, v[1] as Integer))
    obj.name = meta.run
    made << obj
}
addObjects(made)

if (settings.geojson)
    exportObjectsToGeoJson(made, settings.geojson, 'FEATURE_COLLECTION')
if (settings.labels) {
    def out = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY)
    out.raster.setDataElements(0, 0, w, h, labels)
    ImageIO.write(out, 'png', new File(settings.labels))
}
if (settings.image) {
    def out = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR)
    out.raster.setDataElements(0, 0, w, h, rgb)  // data elements are in band order, R G B
    ImageIO.write(out, 'png', new File(settings.image))
}
double mm2 = (mpp / 1000) * (mpp / 1000)
def areas = LAYERS.collect { n, v -> String.format('%s %.1f mm²', n, Tiles.count(labels, v[0] as int) * mm2) }
println String.format('%s: %s (%d x %d px at %.1f µm/px on %s; %.1f s read, %.1f s model)', server.metadata.name,
        areas.join(', '), w, h, mpp, device, (t1 - t0) / 1e9, (t2 - t1) / 1e9)


@CompileStatic
class Tiles {

    static final int READ_TILE = 4096  // level pixels per side of one readRegion call
    static final long WHOLE_LEVEL_PX = 1L << 28  // larger levels are resampled in strips, as the Python package does
    static final int STRIP_ROWS = 512

    /**
     * RGB bytes (H, W, 3) of the whole image at `outW` x `outH`, read as the Python package reads a slide: the coarsest
     * pyramid level at least as fine as the output, resampled with OpenCV (area averaging when shrinking, bilinear
     * when enlarging). `base` is the µm/px of level 0, `mpp` the output's.
     */
    static byte[] readAt(ImageServer<BufferedImage> server, double base, double mpp, int outW, int outH) {
        ImageResolutionLevel level = server.metadata.getLevel(0)
        double best = -1
        for (int i = 0; i < server.nResolutions(); i++) {
            ImageResolutionLevel lv = server.metadata.getLevel(i)
            double m = base * server.width / lv.width
            if (m <= mpp * 1.001 && m > best) {
                level = lv
                best = m
            }
        }
        int lw = level.width, lh = level.height
        int interp = outW < lw ? opencv_imgproc.INTER_AREA : opencv_imgproc.INTER_LINEAR
        if ((long) lw * lh <= WHOLE_LEVEL_PX)
            return resize(readRows(server, level, 0, lh), lw, lh, outW, outH, interp)
        byte[] out = new byte[3 * outW * outH]
        double fy = (double) lh / outH
        for (int r0 = 0; r0 < outH; r0 += STRIP_ROWS) {
            int r1 = Math.min(r0 + STRIP_ROWS, outH)
            int s0 = (int) Math.floor(r0 * fy), s1 = (int) Math.min(Math.ceil(r1 * fy), (double) lh)
            byte[] strip = resize(readRows(server, level, s0, s1), lw, s1 - s0, outW, r1 - r0, interp)
            System.arraycopy(strip, 0, out, 3 * r0 * outW, strip.length)
        }
        return out
    }

    /** Rows `s0` to `s1` of a pyramid level as RGB bytes, without resampling; transparent pixels become white. */
    static byte[] readRows(ImageServer<BufferedImage> server, ImageResolutionLevel level, int s0, int s1) {
        double ds = level.downsample
        int lw = level.width, rows = s1 - s0
        byte[] out = new byte[3 * lw * rows]
        Arrays.fill(out, (byte) 0xff)
        for (int r0 = 0; r0 < rows; r0 += READ_TILE) {
            int r1 = Math.min(r0 + READ_TILE, rows)
            int y = (int) Math.round((s0 + r0) * ds)
            int h = (int) Math.min(Math.round((r1 - r0) * ds), server.height - y)
            for (int c0 = 0; c0 < lw; c0 += READ_TILE) {
                int c1 = Math.min(c0 + READ_TILE, lw)
                int x = (int) Math.round(c0 * ds)
                int w = (int) Math.min(Math.round((c1 - c0) * ds), server.width - x)
                BufferedImage img = server.readRegion(RegionRequest.createInstance(server.path, ds, x, y, w, h))
                int iw = Math.min(img.width, c1 - c0), ih = Math.min(img.height, r1 - r0)
                int[] argb = img.getRGB(0, 0, iw, ih, null, 0, iw)
                boolean alpha = img.colorModel.hasAlpha()
                for (int r = 0; r < ih; r++) {
                    for (int c = 0; c < iw; c++) {
                        int p = argb[r * iw + c]
                        if (alpha && (p >>> 24) == 0)
                            continue
                        int o = 3 * ((r0 + r) * lw + c0 + c)
                        out[o] = (byte) (p >> 16)
                        out[o + 1] = (byte) (p >> 8)
                        out[o + 2] = (byte) p
                    }
                }
            }
        }
        return out
    }

    static byte[] resize(byte[] src, int w, int h, int outW, int outH, int interp) {
        if (w == outW && h == outH)
            return src
        Mat a = new Mat(h, w, opencv_core.CV_8UC3)
        Mat b = new Mat()
        try {
            a.data().put(src, 0, src.length)
            opencv_imgproc.resize(a, b, new Size(outW, outH), 0, 0, interp)
            byte[] out = new byte[3 * outW * outH]
            b.data().get(out)
            return out
        } finally {
            a.close()
            b.close()
        }
    }

    /** Planar float RGB (3, H, W) in 0..255 from (H, W, 3) bytes. */
    static float[] toCHW(byte[] hwc, int n) {
        float[] x = new float[3 * n]
        for (int i = 0; i < n; i++) {
            x[i] = (float) (hwc[3 * i] & 0xff)
            x[n + i] = (float) (hwc[3 * i + 1] & 0xff)
            x[2 * n + i] = (float) (hwc[3 * i + 2] & 0xff)
        }
        return x
    }

    static List<Integer> starts(int n, int tile, int overlap) {
        if (n <= tile)
            return [0]
        def s = new TreeSet<Integer>()
        for (int v = 0; v < n - tile; v += tile - overlap)
            s.add(v)
        s.add(n - tile)
        return new ArrayList<Integer>(s)
    }

    /** 1-D blending weight of a tile: rises over `overlap` pixels on sides that have a neighbour. */
    static float[] ramp(int n, int overlap, boolean start, boolean end) {
        float[] r = new float[n]
        Arrays.fill(r, 1f)
        int k = Math.min(overlap, n >> 1)
        for (int i = 0; i < k; i++) {
            float v = (float) ((i + 0.5f) / k)
            if (start)
                r[i] = v
            if (end)
                r[n - 1 - i] = v
        }
        return r
    }

    /**
     * Probabilities (k, th, tw) of the tile at (y0, x0). Each side of the tile that is an edge of the image gets
     * `margin` px of white, then white up to a multiple of 32.
     */
    static float[] run(Predictor<NDList, NDList> pred, NDManager manager, float[] img, int h, int w,
                       int y0, int x0, int th, int tw, int k, int margin) {
        int pt = y0 == 0 ? margin : 0, pl = x0 == 0 ? margin : 0
        int pb = y0 + th >= h ? margin : 0, pr = x0 + tw >= w ? margin : 0
        pb += Math.floorMod(-(th + pt + pb), 32)
        pr += Math.floorMod(-(tw + pl + pr), 32)
        int ph = pt + th + pb, pw = pl + tw + pr
        float[] x = new float[3 * ph * pw]
        Arrays.fill(x, 255f)
        for (int c = 0; c < 3; c++)
            for (int y = 0; y < th; y++)
                System.arraycopy(img, c * h * w + (y0 + y) * w + x0, x, c * ph * pw + (pt + y) * pw + pl, tw)
        NDManager sub = manager.newSubManager()
        try {
            NDList out = pred.predict(new NDList(sub.create(x, new Shape(1, 3, ph, pw))))
            NDArray y = out.singletonOrThrow()
            float[] p = y.toFloatArray()
            out.close()
            float[] crop = new float[k * th * tw]
            for (int c = 0; c < k; c++)
                for (int yy = 0; yy < th; yy++)
                    System.arraycopy(p, c * ph * pw + (pt + yy) * pw + pl, crop, c * th * tw + yy * tw, tw)
            return crop
        } finally {
            sub.close()
        }
    }

    /** (k, h, w) probabilities: one pass up to tile² pixels, else overlapping tiles with linear blending. */
    static float[] predict(Predictor<NDList, NDList> pred, NDManager manager, float[] img, int h, int w, int k,
                           int tile, int overlap, int margin) {
        if ((long) h * w <= (long) tile * tile)
            return run(pred, manager, img, h, w, 0, 0, h, w, k, margin)
        int n = h * w
        float[] out = new float[k * n]
        float[] total = new float[n]
        for (int y0 : starts(h, tile, overlap)) {
            for (int x0 : starts(w, tile, overlap)) {
                int th = Math.min(tile, h - y0), tw = Math.min(tile, w - x0)
                float[] p = run(pred, manager, img, h, w, y0, x0, th, tw, k, margin)
                float[] ry = ramp(th, overlap, y0 > 0, y0 + th < h)
                float[] rx = ramp(tw, overlap, x0 > 0, x0 + tw < w)
                for (int y = 0; y < th; y++) {
                    for (int x = 0; x < tw; x++) {
                        // float32 at every step, as numpy does
                        float wt = (float) (ry[y] * rx[x])
                        int i = (y0 + y) * w + x0 + x
                        for (int c = 0; c < k; c++)
                            out[c * n + i] = (float) (out[c * n + i] + (float) (p[c * th * tw + y * tw + x] * wt))
                        total[i] = (float) (total[i] + wt)
                    }
                }
            }
        }
        for (int i = 0; i < n; i++) {
            float t = Math.max(total[i], 1e-6f)
            for (int c = 0; c < k; c++)
                out[c * n + i] = (float) (out[c * n + i] / t)
        }
        return out
    }

    /** Label bits from (tissue, pen, quality, ...) probabilities: pen wins over tissue and quality. */
    static byte[] labels(float[] p, int n, float t) {
        byte[] out = new byte[n]
        for (int i = 0; i < n; i++) {
            boolean pen = p[n + i] >= t
            int v = pen ? 2 : 0
            if (!pen && p[i] >= t)
                v |= 1
            if (!pen && p[2 * n + i] >= t)
                v |= 4
            out[i] = (byte) v
        }
        return out
    }

    static float[] mask(byte[] labels, int bit) {
        float[] m = new float[labels.length]
        for (int i = 0; i < m.length; i++)
            m[i] = (labels[i] & bit) != 0 ? 1f : 0f
        return m
    }

    static long count(byte[] labels, int bit) {
        long s = 0
        for (byte b : labels)
            if ((b & bit) != 0)
                s++
        return s
    }
}
