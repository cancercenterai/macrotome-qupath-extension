package qupath.ext.macrotome;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DownloadTest {

    private static final byte[] DATA = new byte[3_000_000];
    private static final String SHA256;

    static {
        new Random(0).nextBytes(DATA);
        try {
            SHA256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(DATA));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private HttpServer server;
    private int port;
    private final List<String> requests = new ArrayList<>();
    private final List<String> authorizations = new ArrayList<>();

    @TempDir
    Path dir;

    /**
     * Serves /org/repo/resolve/main/model.pt by redirecting to /cdn/model.pt on another host name of the same server
     * (127.0.0.1 instead of localhost), as Hugging Face redirects to its CDN; /org/missing/... is 404, /org/private/...
     * is 401 without a token.
     */
    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            synchronized (requests) {
                requests.add(exchange.getRequestHeaders().getFirst("Host") + path);
                authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            }
            if (path.startsWith("/org/repo/")) {
                exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/cdn/model.pt");
                exchange.sendResponseHeaders(302, -1);
            } else if (path.equals("/cdn/model.pt")) {
                exchange.sendResponseHeaders(200, DATA.length);
                exchange.getResponseBody().write(DATA);
            } else if (path.startsWith("/org/private/")) {
                exchange.sendResponseHeaders(401, -1);
            } else {
                exchange.sendResponseHeaders(404, -1);
            }
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String template() {
        return "http://localhost:" + port + "/{repo}/resolve/{revision}/{file}";
    }

    private static ModelCatalog.Model model(String repo, String sha256) {
        var f = new ModelCatalog.File("model.pt", DATA.length, sha256);
        return new ModelCatalog.Model("m", "M", "test", repo, "main", Map.of("float32", f));
    }

    @Test
    void downloadsChecksAndCaches() throws Exception {
        long[] last = new long[2];
        Path p = ModelCatalog.fetch(model("org/repo", SHA256), "float32", dir, template(), "secret",
                (done, total) -> {
                    last[0] = done;
                    last[1] = total;
                });
        assertArrayEquals(DATA, Files.readAllBytes(p));
        assertEquals(dir.resolve(SHA256.substring(0, 12)).resolve("model.pt"), p);
        assertArrayEquals(new long[]{DATA.length, DATA.length}, last);
        assertEquals(List.of("localhost:" + port + "/org/repo/resolve/main/model.pt", "127.0.0.1:" + port
                + "/cdn/model.pt"), requests);
        // the token goes to the first host only, not to the one it redirects to
        assertEquals("Bearer secret", authorizations.get(0));
        assertNull(authorizations.get(1));

        ModelCatalog.fetch(model("org/repo", SHA256), "float32", dir, template(), "", null);
        assertEquals(2, requests.size(), "a cached file is not downloaded again");
    }

    @Test
    void aWrongHashLeavesNothing() throws Exception {
        var m = model("org/repo", "0".repeat(64));
        var e = assertThrows(IOException.class, () -> ModelCatalog.fetch(m, "float32", dir, template(), "", null));
        assertTrue(e.getMessage().contains("SHA-256"), e.getMessage());
        try (var files = Files.walk(dir)) {
            assertFalse(files.anyMatch(Files::isRegularFile));
        }
    }

    @Test
    void missingAndPrivateFilesSayWhy() {
        var e = assertThrows(IOException.class,
                () -> ModelCatalog.fetch(model("org/missing", SHA256), "float32", dir, template(), "", null));
        assertTrue(e.getMessage().contains("not found"), e.getMessage());
        e = assertThrows(IOException.class,
                () -> ModelCatalog.fetch(model("org/private", SHA256), "float32", dir, template(), "", null));
        assertTrue(e.getMessage().contains("HF_TOKEN"), e.getMessage());
    }

    @Test
    void theCatalogInTheJarHasBothModelsInBothPrecisions() {
        var catalog = ModelCatalog.get();
        assertEquals(List.of("segformer", "segformer-fast"), catalog.models().stream().map(ModelCatalog.Model::id).toList());
        for (var m : catalog.models()) {
            for (String precision : List.of(ModelCatalog.FLOAT32, ModelCatalog.BF16)) {
                var f = m.file(precision);
                assertTrue(f.size() > 1_000_000, f.toString());
                assertTrue(f.sha256().matches("[0-9a-f]{64}"), f.toString());
                assertTrue(f.name().endsWith(".pt"), f.toString());
            }
        }
        assertEquals("https://huggingface.co/CancerCenterAI/macrotome-segformer/resolve/"
                        + "1628f90ca41b046e0046a924121de70e015da0dd/segformer.torchscript.pt",
                ModelCatalog.url(catalog.url(), catalog.find("segformer").orElseThrow(),
                        catalog.find("segformer").orElseThrow().file(ModelCatalog.FLOAT32)).toString());
        assertEquals(ModelCatalog.BF16, ModelCatalog.precisionFor(true));
        assertEquals(ModelCatalog.FLOAT32, ModelCatalog.precisionFor(false));
    }
}
