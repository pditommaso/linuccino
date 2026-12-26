package linuccino.oci;

import com.google.gson.*;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.HexFormat;
import java.util.zip.GZIPInputStream;

/** An image ready to boot: one EROFS file with all layers merged, and the image's configuration. */
public record Image(Path disk, JsonObject config) {
    /** Changes when the same image would give another file. */
    private static final String CONVERSION = "v1";

    /**
     * As docker does: an image pulled before under this reference is used as it is. With {@code ask}, the registry is asked
     * which image the reference names now, and that one is downloaded if it is not cached.
     */
    public static Image pull(String reference, Path cache, boolean ask) throws IOException, InterruptedException {
        Registry registry = new Registry(reference);
        Files.createDirectories(cache);
        Path known = cache.resolve(registry.toString().replaceAll("[/:@]", "_") + ".ref");
        if (!ask && Files.exists(known)) {
            Image image = cached(cache, Files.readString(known));
            if (image != null) return image;
        }
        Registry.Manifest manifest;
        try {
            manifest = registry.manifest(registry.tag);
        } catch (IOException e) {
            if (!Files.exists(known)) throw e;
            Image image = cached(cache, Files.readString(known));
            if (image == null) throw e;
            System.err.println("linuccino: using the cached image, the registry did not answer: " + e);
            return image;
        }
        Image image = cached(cache, manifest.digest());
        if (image == null) image = convert(registry, manifest, cache);
        Files.writeString(known, manifest.digest());
        return image;
    }

    private static Path file(Path cache, String digest, String suffix) {
        return cache.resolve(digest.substring("sha256:".length()) + "." + CONVERSION + suffix);
    }

    private static Image cached(Path cache, String digest) throws IOException {
        Path disk = file(cache, digest, ".erofs");
        if (!Files.exists(disk)) return null; // renamed last, so then the image is whole
        return new Image(disk, JsonParser.parseString(Files.readString(file(cache, digest, ".json"))).getAsJsonObject());
    }

    private static Image convert(Registry registry, Registry.Manifest manifest, Path cache) throws IOException, InterruptedException {
        if (!manifest.json().has("layers")) throw new IOException("not an image manifest this can read");
        byte[] raw = registry.document(Registry.digest(manifest.json().getAsJsonObject("config")));
        JsonObject config = JsonParser.parseString(new String(raw, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
        if (!config.has("os") || !config.get("os").getAsString().equals("linux") || !config.get("architecture").getAsString().equals("arm64"))
            throw new IOException("the image is not for linux/arm64");
        JsonArray layers = manifest.json().getAsJsonArray("layers");
        JsonArray diffs = config.getAsJsonObject("rootfs").getAsJsonArray("diff_ids");
        if (layers.size() != diffs.size()) throw new IOException("the image's layers and configuration do not match");
        Path part = Files.createTempFile(cache, "image", ".part");
        try {
            try (FileChannel out = FileChannel.open(part, StandardOpenOption.WRITE); Erofs erofs = new Erofs(out, cache)) {
                Tree tree = new Tree(erofs);
                for (int i = 0; i < layers.size(); i++) {
                    JsonObject layer = layers.get(i).getAsJsonObject();
                    System.err.printf(java.util.Locale.ROOT, "pulling %s: layer %d of %d, %.1f MB%n", registry, i + 1, layers.size(), layer.get("size").getAsLong() / 1e6);
                    apply(tree, registry.blob(Registry.digest(layer)), diffs.get(i).getAsString());
                }
                erofs.finish(tree.root, "image");
            }
            Files.write(file(cache, manifest.digest(), ".json"), raw);
            Files.move(part, file(cache, manifest.digest(), ".erofs"), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(part);
        }
        return cached(cache, manifest.digest());
    }

    /** Lays one layer over the tree, checking both the bytes sent and what they unpack to. */
    private static void apply(Tree tree, InputStream blob, String diff) throws IOException {
        try (PushbackInputStream in = new PushbackInputStream(blob, 4)) {
            byte[] head = in.readNBytes(4);
            in.unread(head);
            String magic = HexFormat.of().formatHex(head);
            if (magic.equals("28b52ffd")) throw new IOException("layers compressed with zstd are not supported yet");
            InputStream tar = new Registry.Verified(magic.startsWith("1f8b") ? new GZIPInputStream(in, 1 << 16) : in, diff);
            InputStream buffered = new BufferedInputStream(tar, 1 << 16);
            tree.apply(buffered);
            buffered.transferTo(OutputStream.nullOutputStream());
            in.transferTo(OutputStream.nullOutputStream());
        }
    }
}
