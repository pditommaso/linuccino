package linuccino;

import com.google.gson.*;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import linuccino.net.P9;
import linuccino.oci.Image;

/** {@code linuccino run IMAGE}: what to boot, and what the guest's init (guest/init) has to start. */
record Run(Image image, byte[] spec, boolean tty, List<P9.Export> exports) {
    static final String CMDLINE = "console=hvc0 rdinit=/jvm-init quiet loglevel=1";

    static final class Options {
        String image, user, workdir, entrypoint;
        boolean pull, network = true;
        final List<String> env = new ArrayList<>(), args = new ArrayList<>(), volumes = new ArrayList<>();
        /** The host's address and the guest's port. */
        final Map<java.net.InetSocketAddress, Integer> ports = new LinkedHashMap<>();
    }

    static Run prepare(Options o) throws IOException, InterruptedException {
        Image image = Image.pull(o.image, Path.of(System.getProperty("linuccino.cache", "cache")), o.pull);
        JsonObject c = image.config().has("config") && image.config().get("config").isJsonObject()
                ? image.config().getAsJsonObject("config") : new JsonObject();
        boolean tty = "1".equals(System.getenv("LINUCCINO_TTY"));
        List<String> args = new ArrayList<>(o.entrypoint == null ? strings(c, "Entrypoint")
                : o.entrypoint.isEmpty() ? List.of() : List.of(o.entrypoint));
        args.addAll(!o.args.isEmpty() || o.entrypoint != null ? o.args : strings(c, "Cmd"));
        if (args.isEmpty()) throw new IOException("the image names no command: give one");
        Map<String, String> env = new LinkedHashMap<>();
        if (tty) env.put("TERM", Objects.requireNonNullElse(System.getenv("TERM"), "xterm"));
        List<String> given = new ArrayList<>(strings(c, "Env"));
        for (String e : o.env) { // -e NAME takes the host's value, as with docker
            if (e.contains("=")) given.add(e);
            else if (System.getenv(e) != null) given.add(e + "=" + System.getenv(e));
        }
        for (String e : given) env.put(e.split("=", 2)[0], e.contains("=") ? e.split("=", 2)[1] : "");

        JsonObject spec = new JsonObject();
        Gson gson = new Gson();
        spec.add("Args", gson.toJsonTree(args));
        spec.add("Env", gson.toJsonTree(env.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList()));
        spec.addProperty("WorkingDir", o.workdir != null ? o.workdir : string(c, "WorkingDir"));
        spec.addProperty("User", o.user != null ? o.user : string(c, "User"));
        spec.addProperty("Hostname", "linuccino");
        spec.addProperty("Tty", tty);
        spec.addProperty("Rows", size("LINES"));
        spec.addProperty("Cols", size("COLUMNS"));

        spec.addProperty("Network", o.network);
        List<P9.Export> exports = new ArrayList<>();
        JsonArray mounts = new JsonArray();
        for (String v : o.volumes) mounts.add(mount(v, exports));
        spec.add("Mounts", mounts);
        return new Run(image, gson.toJson(spec).getBytes(StandardCharsets.UTF_8), tty, exports);
    }

    /** SOURCE:TARGET[:ro], where a source without a slash is the name of a volume. */
    private static JsonObject mount(String v, List<P9.Export> exports) throws IOException {
        String[] w = v.split(":");
        if (w.length < 2 || w.length > 3 || w[0].isEmpty() || !w[1].startsWith("/") || w.length == 3 && !w[2].matches("ro|rw"))
            throw new IOException("-v takes SOURCE:/TARGET[:ro], not " + v);
        boolean named = !w[0].contains("/") && !w[0].matches("\\.\\.?"), readOnly = w.length == 3 && w[2].equals("ro");
        Path source = Path.of(Objects.requireNonNullElse(System.getenv("LINUCCINO_CWD"), "")).resolve(w[0]);
        if (named) {
            if (!w[0].matches("[a-zA-Z0-9][a-zA-Z0-9_.-]*")) throw new IOException("not a volume's name: " + w[0]);
            source = Files.createDirectories(Path.of(System.getProperty("linuccino.volumes", "volumes"), w[0]));
        } else if (!Files.exists(source)) throw new IOException("-v: there is no " + source);
        if (!Files.isDirectory(source) && !Files.isRegularFile(source)) throw new IOException("-v: not a file or directory: " + source);
        boolean empty = false;
        if (named) try (var s = Files.list(source)) { empty = s.findAny().isEmpty(); }
        P9.Export e = new P9.Export(source, readOnly);
        exports.add(e);
        JsonObject m = new JsonObject();
        m.addProperty("Target", w[1]);
        m.addProperty("File", e.only());
        m.addProperty("ReadOnly", readOnly);
        m.addProperty("Fill", empty && !readOnly); // as docker does, with what the image has there
        return m;
    }

    /** [IP:]PORT:GUESTPORT[/tcp] or one PORT for both. Without an address, only this machine can connect. */
    static void publish(Options o, String p) {
        String[] w = p.replaceFirst("/tcp$", "").split(":");
        try {
            int guest = Integer.parseInt(w[w.length - 1]), host = Integer.parseInt(w[Math.max(0, w.length - 2)]);
            if (w.length > 3 || guest < 1 || guest > 65535 || w.length == 3 && !w[0].matches("[0-9.]+")) throw new NumberFormatException();
            o.ports.put(new java.net.InetSocketAddress(w.length == 3 ? w[0] : "127.0.0.1", host), guest);
        } catch (IllegalArgumentException e) { throw new IllegalArgumentException("-p takes [IP:]PORT:GUESTPORT, not " + p); }
    }

    /** The base with guest/init. The kernel unpacks archives that follow each other. */
    static byte[] initrd(byte[] base) throws IOException {
        ByteArrayOutputStream initrd = new ByteArrayOutputStream();
        initrd.write(base);
        initrd.write(new byte[-initrd.size() & 511]);
        cpio(initrd, "jvm-init", 0100755, Files.readAllBytes(Path.of("assets/init")));
        cpio(initrd, "TRAILER!!!", 0, new byte[0]);
        return initrd.toByteArray();
    }

    /** One file in cpio's "newc" format. */
    private static void cpio(ByteArrayOutputStream out, String name, int mode, byte[] content) throws IOException {
        int start = out.size();
        out.write("070701%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X%08X".formatted(start, mode, 0, 0, 1, 0,
                content.length, 0, 0, 0, 0, name.length() + 1, 0).getBytes(StandardCharsets.US_ASCII));
        out.write(name.getBytes(StandardCharsets.US_ASCII));
        out.write(0);
        out.write(new byte[-out.size() & 3]);
        out.write(content);
        out.write(new byte[-out.size() & 3]);
    }

    private static List<String> strings(JsonObject o, String name) {
        if (!o.has(name) || o.get(name).isJsonNull()) return List.of();
        return o.getAsJsonArray(name).asList().stream().map(JsonElement::getAsString).toList();
    }

    private static String string(JsonObject o, String name) {
        return !o.has(name) || o.get(name).isJsonNull() ? "" : o.get(name).getAsString();
    }

    private static int size(String name) {
        try { return Integer.parseInt(System.getenv(name)); } catch (NumberFormatException e) { return 0; }
    }
}
