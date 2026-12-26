package linuccino.oci;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

/** What {@code docker login} saved for a registry. The user is null when the secret is an identity token. */
record Login(String user, String secret) {
    private static final String HUB = "https://index.docker.io/v1/";

    @Override public String toString() { return "Login[...]"; } // never the secret

    String basic() { return "Basic " + Base64.getEncoder().encodeToString((user + ":" + secret).getBytes(StandardCharsets.UTF_8)); }

    /** Null if there is none. A login that cannot be read is reported, and the pull goes on without it. */
    static Login find(String host) throws InterruptedException {
        String dir = System.getenv("DOCKER_CONFIG");
        Path file = (dir != null && !dir.isEmpty() ? Path.of(dir) : Path.of(System.getProperty("user.home"), ".docker")).resolve("config.json");
        if (!Files.isRegularFile(file)) return null;
        try {
            return read(JsonParser.parseString(Files.readString(file)).getAsJsonObject(), host.equals("registry-1.docker.io") ? HUB : host);
        } catch (IOException | RuntimeException e) { // not its message: a parser's may quote the file
            System.err.println("linuccino: cannot use the docker login for " + host
                    + (e instanceof Unreadable ? ": " + e.getMessage() : " (" + file + ")") + "; pulling without it");
            return null;
        }
    }

    @SuppressWarnings("serial")
    private static final class Unreadable extends IOException { Unreadable(String m) { super(m); } }

    private static Login read(JsonObject config, String server) throws IOException, InterruptedException {
        JsonObject helpers = object(config, "credHelpers"), auths = object(config, "auths");
        if (helpers.has(server)) return ask(helpers.get(server).getAsString(), server);
        for (String key : auths.keySet()) {
            if (!key.equals(server) && !key.replaceFirst("^https?://", "").replaceFirst("/.*", "").equals(server)) continue;
            JsonObject a = auths.getAsJsonObject(key);
            if (a.has("identitytoken")) return new Login(null, a.get("identitytoken").getAsString());
            if (a.has("auth") && !a.get("auth").getAsString().isEmpty()) {
                String both = new String(Base64.getDecoder().decode(a.get("auth").getAsString()), StandardCharsets.UTF_8);
                int colon = both.indexOf(':');
                if (colon < 0) throw new Unreadable("malformed entry");
                return new Login(both.substring(0, colon), both.substring(colon + 1));
            }
            // An empty entry: the login is in the store.
            if (config.has("credsStore")) return ask(config.get("credsStore").getAsString(), key);
        }
        return null;
    }

    private static JsonObject object(JsonObject o, String name) {
        return o.get(name) instanceof JsonObject x ? x : new JsonObject();
    }

    /** Docker's credential helper protocol. */
    private static Login ask(String helper, String server) throws IOException, InterruptedException {
        if (!helper.matches("[\\w.-]+")) throw new Unreadable("bad helper name");
        String program = "docker-credential-" + helper;
        Process p;
        try { p = new ProcessBuilder(program, "get").redirectError(ProcessBuilder.Redirect.DISCARD).start(); }
        catch (IOException e) { throw new Unreadable("cannot run " + program); }
        try {
            try (var in = p.getOutputStream()) { in.write(server.getBytes(StandardCharsets.UTF_8)); }
            catch (IOException e) { /* it ended already: the exit status tells */ }
            if (!p.waitFor(60, TimeUnit.SECONDS)) throw new Unreadable(program + " did not answer"); // the reply fits the pipe
            byte[] reply = p.getInputStream().readAllBytes();
            if (p.exitValue() != 0) throw new Unreadable(program + " has none");
            JsonObject o = JsonParser.parseString(new String(reply, StandardCharsets.UTF_8)).getAsJsonObject();
            String user = o.get("Username").getAsString();
            return new Login(user.equals("<token>") ? null : user, o.get("Secret").getAsString());
        } finally { p.destroyForcibly(); }
    }
}
