package qupath.ext.macrotome;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

/** Downloads a file over HTTP to a path, checking its size and SHA-256; a failed or cancelled download leaves nothing. */
final class Downloader {

    /** Called as the download goes, with the bytes received and the total. */
    @FunctionalInterface
    interface Progress {
        void update(long done, long total);
    }

    private static final int MAX_REDIRECTS = 10;

    private Downloader() {
    }

    /**
     * Downloads {@code uri} to {@code target} through {@code target.part}. {@code token}, if not blank, is sent as a
     * bearer token to the host of {@code uri} only, not to the hosts it redirects to (Hugging Face redirects to a CDN
     * with signed URLs).
     */
    static void download(URI uri, Path target, long size, String sha256, String token, Progress progress)
            throws IOException, InterruptedException {
        Files.createDirectories(target.toAbsolutePath().getParent());
        Path part = target.resolveSibling(target.getFileName() + ".part");
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(30))
                .build();
        HttpResponse<InputStream> response = null;
        URI current = uri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            var request = HttpRequest.newBuilder(current).header("User-Agent", "qupath-extension-macrotome").GET();
            if (token != null && !token.isBlank() && current.getHost() != null
                    && current.getHost().equalsIgnoreCase(uri.getHost()))
                request.header("Authorization", "Bearer " + token);
            response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            int code = response.statusCode();
            if (code < 300 || code >= 400)
                break;
            response.body().close();
            String location = response.headers().firstValue("Location")
                    .orElseThrow(() -> new IOException(uri + ": redirect " + code + " without a location"));
            current = current.resolve(location);
            response = null;
        }
        if (response == null)
            throw new IOException(uri + ": more than " + MAX_REDIRECTS + " redirects");
        int code = response.statusCode();
        if (code != 200) {
            response.body().close();
            throw new IOException(switch (code) {
                case 401, 403 -> uri + ": access denied (" + code + "). The model may not be public yet; set "
                        + "HF_TOKEN to a Hugging Face token that can read it";
                case 404 -> uri + ": not found (404)";
                default -> uri + ": HTTP " + code;
            });
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        long total = response.headers().firstValueAsLong("Content-Length").orElse(size);
        long done = 0;
        try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(part)) {
            byte[] buf = new byte[1 << 16];
            long reported = 0;
            for (int n; (n = in.read(buf)) > 0; ) {
                if (Thread.interrupted())
                    throw new InterruptedException("download cancelled");
                out.write(buf, 0, n);
                digest.update(buf, 0, n);
                done += n;
                if (progress != null && (done - reported >= 1 << 20 || done == total)) {
                    progress.update(done, total);
                    reported = done;
                }
            }
        } catch (IOException | InterruptedException | RuntimeException e) {
            Files.deleteIfExists(part);
            throw e;
        }
        String got = HexFormat.of().formatHex(digest.digest());
        if ((size > 0 && done != size) || (sha256 != null && !sha256.equalsIgnoreCase(got))) {
            Files.deleteIfExists(part);
            throw new IOException(String.format("%s: got %d bytes with SHA-256 %s, expected %d bytes with %s", uri,
                    done, got, size, sha256));
        }
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
