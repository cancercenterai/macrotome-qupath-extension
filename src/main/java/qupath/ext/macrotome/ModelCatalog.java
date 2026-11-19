package qupath.ext.macrotome;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import qupath.lib.gui.UserDirectoryManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The released macrotome models, from {@code models.json} in the jar: where each is downloaded from, and the size and
 * SHA-256 of its float32 and bf16 files. Files are kept in {@code macrotome/models} in QuPath's user directory, or
 * in {@code ~/.macrotome/models} when QuPath has none.
 * <p>
 * {@code MACROTOME_MODEL_URL} (environment) or {@code macrotome.modelUrl} (system property) replaces the download
 * address, with {@code {repo}}, {@code {revision}} and {@code {file}} in it; {@code HF_TOKEN} is sent to Hugging Face
 * for models that are not public.
 */
final class ModelCatalog {

    static final String FLOAT32 = "float32";
    static final String BF16 = "bf16";

    record File(String name, long size, String sha256) {
    }

    record Model(String id, String name, String description, String repo, String revision, Map<String, File> files) {

        File file(String precision) {
            File f = files.get(precision);
            if (f == null)
                throw new IllegalArgumentException(id + " has no " + precision + " file; it has " + files.keySet());
            return f;
        }
    }

    record Catalog(String url, List<Model> models) {

        Optional<Model> find(String id) {
            return models.stream().filter(m -> m.id().equals(id)).findFirst();
        }
    }

    private static Catalog catalog;

    private ModelCatalog() {
    }

    static synchronized Catalog get() {
        if (catalog == null) {
            try (InputStream in = ModelCatalog.class.getResourceAsStream("models.json")) {
                if (in == null)
                    throw new IllegalStateException("models.json is missing from the jar");
                catalog = parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return catalog;
    }

    static Catalog parse(String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        List<Model> models = new ArrayList<>();
        for (var e : root.getAsJsonArray("models")) {
            JsonObject m = e.getAsJsonObject();
            Map<String, File> files = new LinkedHashMap<>();
            m.getAsJsonObject("files").entrySet().forEach(f -> {
                JsonObject o = f.getValue().getAsJsonObject();
                files.put(f.getKey(), new File(o.get("name").getAsString(), o.get("size").getAsLong(),
                        o.get("sha256").getAsString()));
            });
            models.add(new Model(m.get("id").getAsString(), m.get("name").getAsString(),
                    m.get("description").getAsString(), m.get("repo").getAsString(), m.get("revision").getAsString(),
                    Map.copyOf(files)));
        }
        return new Catalog(root.get("url").getAsString(), List.copyOf(models));
    }

    static Optional<Model> find(String id) {
        return get().find(id);
    }

    /** float32 on the CPU and Apple's GPU, bf16 (as the published scores) on an NVIDIA GPU. */
    static String precisionFor(boolean cudaGpu) {
        return cudaGpu ? BF16 : FLOAT32;
    }

    static Path cacheDirectory() {
        Path user = UserDirectoryManager.getInstance().getUserPath();
        return user != null ? user.resolve("macrotome").resolve("models")
                : Path.of(System.getProperty("user.home"), ".macrotome", "models");
    }

    /** Where a file is kept: a folder named after its hash, so that a changed file is downloaded again. */
    static Path cached(Path dir, File f) {
        return dir.resolve(f.sha256().substring(0, 12)).resolve(f.name());
    }

    static boolean isCached(Path dir, File f) {
        Path p = cached(dir, f);
        try {
            return Files.isRegularFile(p) && Files.size(p) == f.size();
        } catch (IOException e) {
            return false;
        }
    }

    static URI url(String template, Model m, File f) {
        return URI.create(template.replace("{repo}", m.repo()).replace("{revision}", m.revision())
                .replace("{file}", f.name()));
    }

    static String urlTemplate() {
        String t = System.getenv("MACROTOME_MODEL_URL");
        if (t == null || t.isBlank())
            t = System.getProperty("macrotome.modelUrl");
        return t == null || t.isBlank() ? get().url() : t;
    }

    /** The cached file of a model, downloaded first if it isn't there. */
    static Path fetch(Model m, String precision, Path dir, String urlTemplate, String token,
                      Downloader.Progress progress) throws IOException, InterruptedException {
        File f = m.file(precision);
        Path target = cached(dir, f);
        if (!isCached(dir, f))
            Downloader.download(url(urlTemplate, m, f), target, f.size(), f.sha256(), token, progress);
        return target;
    }

    static Path fetch(Model m, String precision, Downloader.Progress progress) throws IOException, InterruptedException {
        return fetch(m, precision, cacheDirectory(), urlTemplate(), System.getenv("HF_TOKEN"), progress);
    }
}
