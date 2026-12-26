import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/** Pin the release branch by commit because upstream reuses its latest tag. */
public final class GeoxAssets {
    public static final String COMMIT = "401afc32425fd96507007ce5ec3fd440a4566535";
    public static final Map<String, String> PINS = Map.of(
        "country.mmdb", "fded1433834a974a398e7c8f2841246df152badbbb69264e4c14b24b98a63a66",
        "GeoLite2-ASN.mmdb", "397f7c0549849a70463779c0710aa17c098ab705d98d0231f97e4cf4127a88c8"
    );

    private GeoxAssets() {}

    public static void prepare(Path dir, Path mirror, boolean offline) throws IOException {
        install(dir, PINS, name -> {
            if (mirror != null) return Files.newInputStream(mirror.resolve(name));
            if (offline) throw new IOException("Missing verified " + name + ". Set -PGEOX_ASSETS_DIR for " + COMMIT);
            var url = URI.create("https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/" + COMMIT + "/" + name);
            // A transient 503 from the raw host is retryable. Never change the revision on retry.
            for (int attempt = 1; ; attempt++) {
                var connection = url.toURL().openConnection();
                connection.setConnectTimeout(15_000);
                connection.setReadTimeout(60_000);
                try {
                    return connection.getInputStream();
                } catch (IOException failure) {
                    if (attempt >= 3 || Thread.currentThread().isInterrupted()) throw failure;
                }
            }
        });
    }

    interface Source {
        InputStream open(String name) throws IOException;
    }

    static void install(Path dir, Map<String, String> pins, Source source) throws IOException {
        Files.createDirectories(dir);
        Map<Path, Path> staged = new LinkedHashMap<>();
        try {
            for (var entry : pins.entrySet()) {
                var name = entry.getKey();
                var target = dir.resolve(name);
                if (verified(target, entry.getValue())) continue;
                var part = Files.createTempFile(dir, name, ".part");
                staged.put(target, part);
                try (var input = source.open(name)) {
                    Files.copy(input, part, StandardCopyOption.REPLACE_EXISTING);
                }
                if (!verified(part, entry.getValue())) throw new IOException("GeoX SHA-256 mismatch for " + name);
            }
            // No replacement starts until the entire set has been authenticated.
            for (var pair : staged.entrySet()) {
                Files.move(pair.getValue(), pair.getKey(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            try (var entries = Files.newDirectoryStream(dir)) {
                for (var path : entries) {
                    if (!pins.containsKey(path.getFileName().toString())) Files.delete(path);
                }
            }
        } finally {
            for (var part : staged.values()) Files.deleteIfExists(part);
        }
    }

    static boolean verified(Path path, String expected) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(path), digest)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            return expected.equals(HexFormat.of().formatHex(digest.digest()));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }
}
