package qupath.ext.macrotome;

import ai.djl.Device;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.lib.analysis.images.ContourTracing;
import qupath.lib.analysis.images.SimpleImages;
import qupath.lib.common.ColorTools;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.objects.classes.PathClass;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.GeometryTools;
import qupath.lib.roi.RoiTools;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Tissue, pen and quality annotations of a whole-slide image with a macrotome model, as the macrotome Python package
 * makes them: the image is read at the model's resolution (8 µm/px), cut into overlapping tiles padded with white, and
 * the tiles are blended with linear weights across the overlap. Pen wins over tissue and quality.
 * <p>
 * From a script:
 * <pre>
 * qupath.ext.macrotome.Macrotome.builder()
 *         .model('segformer')
 *         .build()
 *         .segment(getCurrentImageData())
 * </pre>
 * {@code model} is a released model, {@code segformer} or {@code segformer-fast}, downloaded on first use, or the path
 * of a macrotome TorchScript file.
 */
public final class Macrotome {

    private static final Logger logger = LoggerFactory.getLogger(Macrotome.class);

    /** A layer of the model: its name (also the annotation's class), its label bit and its colour. */
    public record Layer(String name, int bit, int rgb) {
    }

    public static final List<Layer> LAYERS = List.of(
            new Layer("tissue", 1, ColorTools.packRGB(0, 150, 210)),
            new Layer("pen", 2, ColorTools.packRGB(200, 0, 170)),
            new Layer("quality", 4, ColorTools.packRGB(245, 140, 0)));

    /** Progress of a run: what it is doing, bytes of a model download, and tiles done out of the total. */
    public interface Listener {
        default void status(String message) {
        }

        default void download(long done, long total) {
        }

        default void progress(int done, int total) {
        }
    }

    private final String model;
    private final String device;
    private final String precision;
    private final int tile;
    private final double threshold;
    private final double baseMpp;
    private final boolean annotate;
    private final Listener listener;

    private Macrotome(Builder b) {
        model = Objects.requireNonNull(b.model, "model: segformer, segformer-fast or the path of a model file");
        device = b.device;
        precision = b.precision;
        tile = b.tile;
        threshold = b.threshold;
        baseMpp = b.baseMpp;
        annotate = b.annotate;
        listener = b.listener == null ? new Listener() {
        } : b.listener;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Segments the whole image and, unless the builder said otherwise, replaces the annotations of an earlier run with
     * one annotation per non-empty layer, named after the model.
     */
    public Result segment(ImageData<BufferedImage> imageData) throws IOException, InterruptedException {
        ImageServer<BufferedImage> server = imageData.getServer();
        // the pixel width, as the package does (NDPI pixels are not square)
        double base = Double.isNaN(baseMpp) ? server.getPixelCalibration().getPixelWidthMicrons() : baseMpp;
        if (Double.isNaN(base) || base <= 0)
            throw new IllegalArgumentException("the image has no pixel size; set baseMpp");
        listener.status("Loading the PyTorch engine (the first run downloads it)");
        Device dev = MacrotomeModel.device(device);
        Path file;
        try {
            file = modelFile(dev);
        } catch (InterruptedException e) {
            logger.info("macrotome {}", e.getMessage());
            throw e;
        }
        ModelInfo info = ModelInfo.read(file);
        int tileSize = tile > 0 ? tile : info.tile();
        if (tileSize <= info.overlap())
            throw new IllegalArgumentException("tile must be larger than the overlap of " + info.overlap() + " px");
        if ("mps".equals(dev.getDeviceType()) && tileSize > 1024)
            logger.warn("The Apple GPU with {} px tiles fills the memory of a Mac with 16 GB; 1024 px tiles fit",
                    tileSize);
        double mpp = info.mpp();
        if (base > mpp * 1.001)
            logger.warn("The image has {} µm/px, coarser than the model's {}, and is enlarged; is it a macro or label "
                    + "image?", String.format("%.2f", base), mpp);
        // output size as Python's round() (half to even)
        int w = Math.max(1, (int) Math.rint(server.getWidth() * base / mpp));
        int h = Math.max(1, (int) Math.rint(server.getHeight() * base / mpp));
        int k = info.layers().size();

        listener.status("Loading " + info.run());
        float[] probs;
        byte[] rgb;
        String deviceName;
        long t0, t1, t2;
        try (MacrotomeModel m = MacrotomeModel.load(file, info, dev)) {
            deviceName = m.device().toString();
            listener.status("Reading the image at " + mpp + " µm/px");
            t0 = System.nanoTime();
            rgb = SlideReader.readAt(server, base, mpp, w, h);
            t1 = System.nanoTime();
            listener.status("Running " + info.run() + " on " + deviceName);
            probs = Tiles.predict(m, Tiles.toCHW(rgb, w * h), h, w, k, tileSize, info.overlap(), info.margin(),
                    listener::progress);
            t2 = System.nanoTime();
        } catch (InterruptedException e) {
            logger.info("macrotome {}", e.getMessage());
            throw e;
        } catch (IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
        byte[] labels = Tiles.labels(probs, w * h, (float) threshold);

        var request = RegionRequest.createInstance(server.getPath(), mpp / base, 0, 0, server.getWidth(),
                server.getHeight());
        double px = request.getDownsample() * request.getDownsample();
        List<PathObject> made = new ArrayList<>();
        Map<String, Double> areas = new LinkedHashMap<>();
        double mm2 = (mpp / 1000) * (mpp / 1000);
        for (Layer layer : LAYERS) {
            areas.put(layer.name(), Tiles.count(labels, layer.bit()) * mm2);
            var mask = SimpleImages.createFloatImage(Tiles.mask(labels, layer.bit()), w, h);
            var geom = ContourTracing.createTracedGeometry(mask, 0.5, 1.5, request);
            if (geom.isEmpty())
                continue;
            // pieces and holes under 9 px (a 3 x 3 square) are left out, as the Python package's GeoJSON does
            var roi = RoiTools.removeSmallPieces(GeometryTools.geometryToROI(geom, request.getImagePlane()), 9 * px,
                    9 * px);
            if (roi.isEmpty())
                continue;
            var obj = PathObjects.createAnnotationObject(roi, PathClass.fromString(layer.name(), layer.rgb()));
            obj.setName(info.run());
            made.add(obj);
        }
        if (annotate) {
            var hierarchy = imageData.getHierarchy();
            var old = hierarchy.getAnnotationObjects().stream()
                    .filter(o -> o.getName() != null && o.getName().startsWith("macrotome") && o.getPathClass() != null
                            && LAYERS.stream().anyMatch(l -> l.name().equals(o.getPathClass().getName())))
                    .toList();
            hierarchy.removeObjects(old, true);
            hierarchy.addObjects(made);
        }
        var result = new Result(server.getMetadata().getName(), info.run(), deviceName, mpp, base, w, h, labels, rgb,
                List.copyOf(made), areas, (t1 - t0) / 1e9, (t2 - t1) / 1e9);
        logger.info(result.summary());
        listener.status(result.summary());
        return result;
    }

    /** The model file: a released model's for the device's precision, downloaded if needed, or the given path. */
    private Path modelFile(Device dev) throws IOException, InterruptedException {
        var released = ModelCatalog.find(model);
        if (released.isEmpty()) {
            Path p = Path.of(model);
            if (!Files.isRegularFile(p))
                throw new IOException(model + ": no such file, and not a released model ("
                        + String.join(", ", ModelCatalog.get().models().stream().map(ModelCatalog.Model::id).toList())
                        + ")");
            return p;
        }
        var m = released.get();
        String prec = precision.isBlank() ? ModelCatalog.precisionFor(dev.isGpu()) : precision;
        var f = m.file(prec);
        if (!ModelCatalog.isCached(ModelCatalog.cacheDirectory(), f))
            listener.status(String.format("Downloading %s (%.0f MB) to %s", m.name(), f.size() / 1e6,
                    ModelCatalog.cacheDirectory()));
        return ModelCatalog.fetch(m, prec, listener::download);
    }

    /** The Groovy code that repeats this run on the current image, for QuPath's workflow history. */
    public String toScript() {
        var s = new StringBuilder("qupath.ext.macrotome.Macrotome.builder()\n");
        s.append("        .model(").append(quote(model)).append(")\n");
        if (device != null && !device.isBlank())
            s.append("        .device(").append(quote(device)).append(")\n");
        if (!precision.isBlank())
            s.append("        .precision(").append(quote(precision)).append(")\n");
        if (tile > 0)
            s.append("        .tile(").append(tile).append(")\n");
        s.append("        .threshold(").append(threshold).append(")\n");
        if (!Double.isNaN(baseMpp))
            s.append("        .baseMpp(").append(baseMpp).append(")\n");
        s.append("        .build()\n        .segment(getCurrentImageData())");
        return s.toString();
    }

    private static String quote(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    public static final class Builder {

        private String model;
        private String device = "";
        private String precision = "";
        private int tile = 0;
        private double threshold = 0.5;
        private double baseMpp = Double.NaN;
        private boolean annotate = true;
        private Listener listener;

        private Builder() {
        }

        /** A macrotome TorchScript file, e.g. {@code segformer.torchscript.pt}. */
        public Builder model(Path path) {
            model = path.toString();
            return this;
        }

        /** {@code segformer} or {@code segformer-fast}, downloaded on first use, or the path of a model file. */
        public Builder model(String model) {
            this.model = model;
            return this;
        }

        /**
         * {@code float32} or {@code bf16} for a released model; empty (the default): bf16, as the published scores, on
         * an NVIDIA GPU, float32 elsewhere. bf16 runs only on an NVIDIA GPU.
         */
        public Builder precision(String precision) {
            this.precision = precision == null ? "" : precision;
            return this;
        }

        /** {@code cpu}, {@code gpu} or {@code mps}; empty (the default): the GPU when DJL finds one, else the CPU. */
        public Builder device(String device) {
            this.device = device == null ? "" : device;
            return this;
        }

        /** Tile side in px; 0 (the default): the model's, 2048. Smaller tiles need less memory but change the result. */
        public Builder tile(int tile) {
            this.tile = tile;
            return this;
        }

        public Builder threshold(double threshold) {
            this.threshold = threshold;
            return this;
        }

        /** µm/px of the full-resolution image, for images that don't record it. */
        public Builder baseMpp(double baseMpp) {
            this.baseMpp = baseMpp;
            return this;
        }

        /** Whether {@link Macrotome#segment} replaces the annotations; true by default. */
        public Builder annotate(boolean annotate) {
            this.annotate = annotate;
            return this;
        }

        public Builder listener(Listener listener) {
            this.listener = listener;
            return this;
        }

        public Macrotome build() {
            return new Macrotome(this);
        }
    }

    /**
     * What a run made: the label bits (tissue 1, pen 2, quality 4) and the RGB image the model saw, both
     * {@code width x height} at {@code mpp} µm/px, the annotations, and the area of each layer in mm².
     */
    public record Result(String image, String run, String device, double mpp, double baseMpp, int width, int height,
                         byte[] labels, byte[] rgb, List<PathObject> annotations, Map<String, Double> areas,
                         double readSeconds, double modelSeconds) {

        public void writeLabels(String path) throws IOException {
            var out = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
            out.getRaster().setDataElements(0, 0, width, height, labels);
            ImageIO.write(out, "png", Path.of(path).toFile());
        }

        public void writeImage(String path) throws IOException {
            var out = new BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR);
            out.getRaster().setDataElements(0, 0, width, height, rgb);  // data elements are in band order, R G B
            ImageIO.write(out, "png", Path.of(path).toFile());
        }

        public String summary() {
            var parts = new ArrayList<String>();
            areas.forEach((name, a) -> parts.add(String.format("%s %.1f mm²", name, a)));
            return String.format("%s: %s (%d x %d px at %.1f µm/px on %s; %.1f s read, %.1f s model)", image,
                    String.join(", ", parts), width, height, mpp, device, readSeconds, modelSeconds);
        }
    }
}
