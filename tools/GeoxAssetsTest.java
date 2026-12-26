import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;

/** No network or Android runtime required. Uses the same cache and commit path as the Gradle task. */
public final class GeoxAssetsTest {
    public static void main(String[] args) throws Exception {
        var dir = Files.createTempDirectory("geox-test-");
        var values = new LinkedHashMap<String, byte[]>();
        values.put("country.mmdb", new byte[] {1, 2, 3});
        values.put("GeoLite2-ASN.mmdb", new byte[] {4, 5, 6});
        var pins = new LinkedHashMap<String, String>();
        var sha256 = MessageDigest.getInstance("SHA-256");
        values.forEach((name, value) -> pins.put(name, HexFormat.of().formatHex(sha256.digest(value))));
        GeoxAssets.Source valid = name -> new ByteArrayInputStream(values.get(name));
        var waits = new java.util.ArrayList<Long>();
        var delayed = GeoxAssets.retrying(name -> {
            if (waits.size() < 3) throw new IOException("503");
            return valid.open(name);
        }, waits::add);
        GeoxAssets.install(dir, pins, delayed);
        if (!waits.equals(java.util.List.of(1000L, 2000L, 4000L))) throw new AssertionError(waits);
        waits.clear();
        try {
            GeoxAssets.retrying(name -> { throw new IOException("503"); }, waits::add).open("country.mmdb");
            throw new AssertionError("Accepted a failed request");
        } catch (IOException expected) {
            if (!waits.equals(java.util.List.of(1000L, 2000L, 4000L, 8000L))) throw new AssertionError(waits);
        }
        try {
            GeoxAssets.retrying(name -> { throw new IOException("503"); },
                ignored -> { throw new InterruptedException(); }).open("country.mmdb");
            throw new AssertionError("Retried after cancellation");
        } catch (IOException expected) {
            if (!Thread.interrupted()) throw new AssertionError("Lost interrupt");
        }
        GeoxAssets.install(dir, pins, name -> { throw new AssertionError("Unexpected download"); });
        var first = dir.resolve("country.mmdb");
        var second = dir.resolve("GeoLite2-ASN.mmdb");
        for (boolean interrupt : new boolean[] {false, true}) {
            Files.write(first, new byte[] {42});
            Files.write(second, new byte[] {0, 0, 0});
            try {
                GeoxAssets.install(dir, pins, name -> {
                    if (name.equals("country.mmdb")) return valid.open(name);
                    if (interrupt) throw new IOException("Interrupted");
                    return new ByteArrayInputStream(new byte[] {4, 5});
                });
                throw new AssertionError("Accepted an incomplete download");
            } catch (IOException expected) {
                if (Files.size(first) != 1 || Files.readAllBytes(second)[0] != 0) {
                    throw new AssertionError("A partial update was published");
                }
            }
            GeoxAssets.install(dir, pins, valid);
            for (var entry : values.entrySet()) {
                if (!java.util.Arrays.equals(entry.getValue(), Files.readAllBytes(dir.resolve(entry.getKey())))) {
                    throw new AssertionError(entry.getKey());
                }
            }
        }
        Files.delete(first);
        Files.delete(second);
        Files.delete(dir);
        if (args.length == 1) {
            var input = Path.of(args[0]);
            for (var entry : GeoxAssets.PINS.entrySet()) {
                if (!GeoxAssets.verified(input.resolve(entry.getKey()), entry.getValue())) {
                    throw new AssertionError("Unverified asset " + entry.getKey());
                }
            }
        }
    }
}
