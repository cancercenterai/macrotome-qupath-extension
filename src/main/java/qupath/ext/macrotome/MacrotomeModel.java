package qupath.ext.macrotome;

import ai.djl.Device;
import ai.djl.MalformedModelException;
import ai.djl.engine.Engine;
import ai.djl.inference.Predictor;
import ai.djl.ndarray.NDList;
import ai.djl.ndarray.NDManager;
import ai.djl.ndarray.types.Shape;
import ai.djl.repository.zoo.Criteria;
import ai.djl.repository.zoo.ModelNotFoundException;
import ai.djl.repository.zoo.ZooModel;
import ai.djl.translate.NoopTranslator;
import ai.djl.translate.TranslateException;
import qupath.ext.djl.DjlTools;

import java.io.IOException;
import java.nio.file.Path;

/** A macrotome TorchScript file loaded through DJL's PyTorch engine, as a {@link Tiles.TileModel}. */
final class MacrotomeModel implements Tiles.TileModel, AutoCloseable {

    private final ModelInfo info;
    private final Device device;
    private final ZooModel<NDList, NDList> model;
    private final Predictor<NDList, NDList> predictor;

    private MacrotomeModel(ModelInfo info, Device device, ZooModel<NDList, NDList> model) {
        this.info = info;
        this.device = device;
        this.model = model;
        this.predictor = model.newPredictor();
    }

    /**
     * The device for a name: {@code cpu}, {@code gpu}, {@code mps}, or empty for the GPU when DJL finds one, else the
     * CPU. The first call downloads the PyTorch engine.
     */
    static Device device(String name) {
        Engine engine = DjlTools.getEngine(DjlTools.ENGINE_PYTORCH, true);
        return name == null || name.isBlank() ? engine.defaultDevice() : Device.fromName(name);
    }

    /** Loads a model file on a device. */
    static MacrotomeModel load(Path path, ModelInfo info, Device device) throws IOException {
        if (info.needsCuda() && !device.isGpu())
            throw new IllegalArgumentException(path.getFileName() + " needs an NVIDIA GPU; on " + device
                    + " use the float32 file (without -bf16)");
        var criteria = Criteria.builder()
                .setTypes(NDList.class, NDList.class)
                .optModelPath(path)
                .optEngine(DjlTools.ENGINE_PYTORCH)
                .optDevice(device)
                .optOption("mapLocation", "true")
                .optTranslator(new NoopTranslator())
                .build();
        try {
            return new MacrotomeModel(info, device, criteria.loadModel());
        } catch (ModelNotFoundException | MalformedModelException e) {
            throw new IOException("cannot load " + path.getFileName() + ": " + e.getMessage(), e);
        }
    }

    ModelInfo info() {
        return info;
    }

    Device device() {
        return device;
    }

    @Override
    public float[] apply(float[] chw, int h, int w) throws TranslateException {
        try (NDManager manager = model.getNDManager().newSubManager()) {
            NDList out = predictor.predict(new NDList(manager.create(chw, new Shape(1, 3, h, w))));
            float[] p = out.singletonOrThrow().toFloatArray();
            out.close();
            return p;
        }
    }

    @Override
    public void close() {
        predictor.close();
        model.close();
    }
}
