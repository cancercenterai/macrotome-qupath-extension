package qupath.ext.macrotome;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * What a macrotome TorchScript file says about itself in its {@code macrotome.json}: the run, the layers, the
 * resolution, tile, overlap and margin it was trained with, and its precision. Read from the file without loading
 * the model.
 */
record ModelInfo(String run, List<String> layers, double mpp, int tile, int overlap, int margin, String precision) {

    boolean needsCuda() {
        return precision != null && precision.contains("CUDA");
    }

    static ModelInfo read(Path path) throws IOException {
        try (ZipFile zip = new ZipFile(path.toFile())) {
            ZipEntry entry = zip.stream()
                    .filter(e -> e.getName().endsWith("/extra/macrotome.json"))
                    .findFirst()
                    .orElseThrow(() -> new IOException(path.getFileName() + " has no macrotome.json: not a macrotome model file"));
            try (var in = zip.getInputStream(entry)) {
                return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
    }

    static ModelInfo parse(String json) {
        JsonObject o = JsonParser.parseString(json).getAsJsonObject();
        List<String> layers = new ArrayList<>();
        o.getAsJsonArray("layers").forEach(e -> layers.add(e.getAsString()));
        if (layers.size() < 3 || !layers.subList(0, 3).equals(List.of("tissue", "pen", "quality")))
            throw new IllegalArgumentException("layers " + layers + ": expected tissue, pen, quality");
        int margin = o.has("margin") && !o.get("margin").isJsonNull() ? o.get("margin").getAsInt() : 0;
        return new ModelInfo(o.get("run").getAsString(), List.copyOf(layers), o.get("mpp").getAsDouble(),
                o.get("tile").getAsInt(), o.get("overlap").getAsInt(), margin,
                o.has("precision") ? o.get("precision").getAsString() : "float32");
    }
}
