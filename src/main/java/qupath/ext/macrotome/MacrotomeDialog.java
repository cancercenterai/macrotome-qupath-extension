package qupath.ext.macrotome;

import javafx.application.Platform;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.IntegerProperty;
import javafx.beans.property.StringProperty;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.Spinner;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.util.StringConverter;
import qupath.fx.dialogs.Dialogs;
import qupath.fx.dialogs.FileChoosers;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.prefs.PathPrefs;
import qupath.lib.plugins.workflow.DefaultScriptableWorkflowStep;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

/** The dialog of Extensions › macrotome: model, device, tile and threshold; runs on the open image. */
final class MacrotomeDialog {

    private static final String TITLE = "macrotome";

    private static final String FILE = "file";

    private static final StringProperty choicePref = PathPrefs.createPersistentPreference("macrotome.modelChoice",
            "segformer");
    private static final StringProperty modelPref = PathPrefs.createPersistentPreference("macrotome.model", "");
    private static final StringProperty devicePref = PathPrefs.createPersistentPreference("macrotome.device", "");
    private static final IntegerProperty tilePref = PathPrefs.createPersistentPreference("macrotome.tile", 0);
    private static final DoubleProperty thresholdPref = PathPrefs.createPersistentPreference("macrotome.threshold",
            0.5);

    private static final Map<String, String> DEVICES = new LinkedHashMap<>();

    static {
        DEVICES.put("", "Automatic: the NVIDIA GPU if there is one, else the CPU");
        DEVICES.put("cpu", "CPU");
        DEVICES.put("gpu", "NVIDIA GPU (CUDA)");
        DEVICES.put("mps", "Apple GPU (MPS): with tiles of 1024 px on 16 GB");
    }

    private static MacrotomeDialog instance;

    private final QuPathGUI qupath;
    private final ExecutorService executor;
    private final Stage stage = new Stage();
    private final Label modelInfo = new Label();
    private final ComboBox<String> model = new ComboBox<>();
    private final Label status = new Label("Runs on the whole open image and replaces the annotations of an earlier run.");
    private final ProgressBar progress = new ProgressBar(0);
    private final Button run = new Button("Run");
    private final Button cancel = new Button("Close");
    private Task<Macrotome.Result> task;

    static void show(QuPathGUI qupath) {
        if (instance == null)
            instance = new MacrotomeDialog(qupath);
        instance.stage.show();
        instance.stage.toFront();
    }

    private MacrotomeDialog(QuPathGUI qupath) {
        this.qupath = qupath;
        this.executor = qupath.getThreadPoolManager().getSingleThreadExecutor(this);

        var choices = new LinkedHashMap<String, String>();
        for (var m : ModelCatalog.get().models())
            choices.put(m.id(), String.format("%s: %s, %.0f MB", m.name(), m.description(),
                    m.file(ModelCatalog.FLOAT32).size() / 1e6));
        choices.put(FILE, "Other file…");
        model.getItems().setAll(choices.keySet());
        model.setConverter(converter(choices));
        model.getSelectionModel().select(choices.containsKey(choicePref.get()) ? choicePref.get() : "segformer");

        var modelField = new TextField();
        modelField.textProperty().bindBidirectional(modelPref);
        modelField.setPrefColumnCount(36);
        var choose = new Button("Choose…");
        choose.setOnAction(e -> chooseModel());
        var fileRow = new HBox(6, modelField, choose);
        HBox.setHgrow(modelField, Priority.ALWAYS);
        fileRow.visibleProperty().bind(model.valueProperty().isEqualTo(FILE));
        fileRow.managedProperty().bind(fileRow.visibleProperty());
        model.valueProperty().addListener((v, o, n) -> {
            choicePref.set(n == null ? "segformer" : n);
            describeModel();
            stage.sizeToScene();
        });
        modelPref.addListener((v, o, n) -> describeModel());
        modelInfo.setWrapText(true);
        modelInfo.setMaxWidth(480);
        describeModel();

        var device = new ComboBox<String>();
        device.getItems().setAll(DEVICES.keySet());
        device.setConverter(converter(DEVICES));
        device.getSelectionModel().select(DEVICES.containsKey(devicePref.get()) ? devicePref.get() : "");

        var tiles = new LinkedHashMap<Integer, String>();
        tiles.put(0, "The model's (2048 px)");
        tiles.put(1024, "1024 px: less memory, a different result");
        var tile = new ComboBox<Integer>();
        tile.getItems().setAll(tiles.keySet());
        tile.setConverter(converter(tiles));
        tile.getSelectionModel().select(tiles.containsKey(tilePref.get()) ? (Integer) tilePref.get() : (Integer) 0);
        tile.valueProperty().addListener((v, o, n) -> tilePref.set(n == null ? 0 : n));
        device.valueProperty().addListener((v, o, n) -> {
            devicePref.set(n == null ? "" : n);
            // the Apple GPU fills 16 GB with the model's 2048 px tiles
            if ("mps".equals(n) && Integer.valueOf(0).equals(tile.getValue()))
                tile.getSelectionModel().select(Integer.valueOf(1024));
        });

        var threshold = new Spinner<Double>(0.05, 0.95, thresholdPref.get(), 0.05);
        threshold.setEditable(true);
        threshold.valueProperty().addListener((v, o, n) -> thresholdPref.set(n));

        var grid = new GridPane();
        grid.setHgap(8);
        grid.setVgap(8);
        grid.setPadding(new Insets(12));
        int r = 0;
        grid.addRow(r++, new Label("Model"), model);
        grid.add(fileRow, 1, r++);
        grid.add(modelInfo, 1, r++);
        grid.addRow(r++, new Label("Device"), device);
        grid.addRow(r++, new Label("Tile"), tile);
        grid.addRow(r++, new Label("Threshold"), threshold);
        progress.setMaxWidth(Double.MAX_VALUE);
        progress.setVisible(false);
        grid.add(progress, 0, r++, 2, 1);
        status.setWrapText(true);
        status.setMaxWidth(560);
        grid.add(status, 0, r++, 2, 1);
        var buttons = new HBox(8, run, cancel);
        grid.add(buttons, 0, r, 2, 1);
        run.setDefaultButton(true);
        run.setOnAction(e -> start());
        cancel.setOnAction(e -> {
            if (task != null && task.isRunning())
                task.cancel(true);
            else
                stage.hide();
        });

        stage.setTitle(TITLE);
        stage.initOwner(qupath.getStage());
        stage.setScene(new Scene(grid));
        stage.setResizable(false);
    }

    private static <T> StringConverter<T> converter(Map<T, String> labels) {
        return new StringConverter<>() {
            @Override
            public String toString(T t) {
                return labels.getOrDefault(t, String.valueOf(t));
            }

            @Override
            public T fromString(String s) {
                return labels.entrySet().stream().filter(e -> e.getValue().equals(s)).map(Map.Entry::getKey)
                        .findFirst().orElse(null);
            }
        };
    }

    private void chooseModel() {
        File dir = null;
        if (!modelPref.get().isBlank()) {
            Path parent = Path.of(modelPref.get()).getParent();
            if (parent != null && Files.isDirectory(parent))
                dir = parent.toFile();
        }
        File f = FileChoosers.promptForFile(stage, "macrotome model file", dir,
                new FileChooser.ExtensionFilter("TorchScript model", List.of("*.pt")));
        if (f != null)
            modelPref.set(f.getAbsolutePath());
    }

    private void describeModel() {
        String choice = model.getValue();
        var released = choice == null ? java.util.Optional.<ModelCatalog.Model>empty() : ModelCatalog.find(choice);
        if (released.isPresent()) {
            var m = released.get();
            Path dir = ModelCatalog.cacheDirectory();
            boolean f32 = ModelCatalog.isCached(dir, m.file(ModelCatalog.FLOAT32));
            boolean bf16 = ModelCatalog.isCached(dir, m.file(ModelCatalog.BF16));
            String have = f32 && bf16 ? "Downloaded." : f32 ? "Downloaded for the CPU and Apple's GPU."
                    : bf16 ? "Downloaded for an NVIDIA GPU." : "Downloaded on first use.";
            modelInfo.setText(have + " An NVIDIA GPU runs it in bfloat16, as the published scores; other devices in "
                    + "float32.");
            return;
        }
        String path = modelPref.get();
        if (path == null || path.isBlank()) {
            modelInfo.setText("A macrotome TorchScript file (.pt)");
            return;
        }
        try {
            ModelInfo info = ModelInfo.read(Path.of(path));
            modelInfo.setText(info.run() + ", " + info.precision()
                    + (info.needsCuda() ? ": needs an NVIDIA GPU" : ""));
        } catch (Exception e) {
            modelInfo.setText(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** The tile size a run will use: the chosen one, or the model's. */
    private int tileSize() {
        if (tilePref.get() > 0)
            return tilePref.get();
        if (!FILE.equals(model.getValue()))
            return 2048;
        try {
            return ModelInfo.read(Path.of(modelPref.get())).tile();
        } catch (Exception e) {
            return 2048;
        }
    }

    private void running(boolean on) {
        run.setDisable(on);
        cancel.setText(on ? "Cancel" : "Close");
        progress.setVisible(on);
        if (on)
            progress.setProgress(ProgressBar.INDETERMINATE_PROGRESS);
    }

    private void start() {
        var imageData = qupath.getImageData();
        if (imageData == null) {
            Dialogs.showErrorMessage(TITLE, "Open an image first.");
            return;
        }
        boolean file = FILE.equals(model.getValue());
        if (file && modelPref.get().isBlank()) {
            Dialogs.showErrorMessage(TITLE, "Choose a model file first.");
            return;
        }
        String modelName = file ? modelPref.get() : model.getValue();
        int tileSize = tileSize();
        if ("mps".equals(devicePref.get()) && tileSize > 1024 && !Dialogs.showConfirmDialog(TITLE, String.format(
                "With the Apple GPU, %d px tiles need more memory than a Mac with 16 GB has: the memory fills up and "
                        + "the Mac slows down until the run ends, also after Cancel. 1024 px tiles fit, but change the "
                        + "result.%n%nRun with %d px tiles anyway?", tileSize, tileSize)))
            return;
        Macrotome macrotome = Macrotome.builder()
                .model(modelName)
                .device(devicePref.get())
                .tile(tilePref.get())
                .threshold(thresholdPref.get())
                .listener(new Macrotome.Listener() {
                    @Override
                    public void status(String message) {
                        Platform.runLater(() -> status.setText(message));
                    }

                    @Override
                    public void download(long done, long total) {
                        Platform.runLater(() -> {
                            progress.setProgress((double) done / total);
                            status.setText(String.format("Downloading: %.0f of %.0f MB", done / 1e6, total / 1e6));
                        });
                    }

                    @Override
                    public void progress(int done, int total) {
                        Platform.runLater(() -> progress.setProgress((double) done / total));
                    }
                })
                .build();
        task = new Task<>() {
            @Override
            protected Macrotome.Result call() throws Exception {
                return macrotome.segment(imageData);
            }
        };
        task.setOnSucceeded(e -> {
            running(false);
            var result = task.getValue();
            var areas = new StringBuilder();
            result.areas().forEach((name, a) -> areas.append(areas.isEmpty() ? "" : ", ")
                    .append(String.format("%s %.1f mm²", name, a)));
            status.setText(String.format("%s%n%d x %d px at %.1f µm/px on %s: %.1f s reading, %.1f s model", areas,
                    result.width(), result.height(), result.mpp(), result.device(), result.readSeconds(),
                    result.modelSeconds()));
            describeModel();
            stage.sizeToScene();
            var params = new LinkedHashMap<String, Object>();
            params.put("model", modelName);
            params.put("device", devicePref.get());
            params.put("tile", tilePref.get());
            params.put("threshold", thresholdPref.get());
            imageData.getHistoryWorkflow().addStep(new DefaultScriptableWorkflowStep("macrotome", params,
                    macrotome.toScript()));
        });
        task.setOnCancelled(e -> {
            running(false);
            status.setText("Cancelled.");
        });
        task.setOnFailed(e -> {
            running(false);
            Throwable ex = task.getException();
            status.setText("Failed: " + (ex.getMessage() == null ? ex : ex.getMessage()));
            stage.sizeToScene();
            Dialogs.showErrorMessage(TITLE, ex);
        });
        running(true);
        executor.submit(task);
    }
}
