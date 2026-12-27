package linuccino.oci;

import com.google.gson.*;
import java.io.*;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Duration;
import java.util.HexFormat;
import java.util.regex.*;

/** Reads one repository of a registry (OCI distribution specification). */
final class Registry {
    private static final String TYPES = String.join(",", "application/vnd.oci.image.index.v1+json",
            "application/vnd.docker.distribution.manifest.list.v2+json", "application/vnd.oci.image.manifest.v1+json",
            "application/vnd.docker.distribution.manifest.v2+json");
    private static final int MAX_DOCUMENT = 8 << 20;
    private static final Pattern FIELD = Pattern.compile("(\\w+)=\"([^\"]*)\"");
    static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");

    final String host, repository, tag;
    // Redirects are followed by hand: the login and the token must not reach the storage a registry points to.
    private static final class Http { // made when used: a cached image needs none, and its thread delays the JVM's exit
        static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    }
    private String authorization; // the header's value
    private boolean loggedIn;

    /** A reference as docker reads it: [registry/]name[:tag][@digest]. */
    Registry(String reference) {
        String name = reference, version = "latest";
        int at = name.indexOf('@');
        if (at >= 0) {
            version = name.substring(at + 1);
            name = name.substring(0, at);
            if (!DIGEST.matcher(version).matches()) throw new IllegalArgumentException("not a sha256 digest: " + version);
        }
        int colon = name.indexOf(':', name.lastIndexOf('/') + 1);
        if (colon >= 0) {
            if (at < 0) version = name.substring(colon + 1);
            name = name.substring(0, colon);
        }
        int slash = name.indexOf('/');
        String first = slash < 0 ? "" : name.substring(0, slash);
        boolean named = first.contains(".") || first.contains(":") || first.equals("localhost");
        String registry = named ? first : "docker.io", path = named ? name.substring(slash + 1) : name;
        if (registry.equals("docker.io") || registry.equals("index.docker.io")) {
            registry = "registry-1.docker.io";
            if (!path.contains("/")) path = "library/" + path;
        }
        if (!path.matches("[a-z0-9]+([._/-]+[a-z0-9]+)*") || at < 0 && !version.matches("\\w[\\w.-]{0,127}"))
            throw new IllegalArgumentException("not an image reference: " + reference);
        host = registry;
        repository = path;
        tag = version;
    }

    @Override public String toString() { return host + "/" + repository + (tag.contains(":") ? "@" : ":") + tag; }

    record Manifest(String digest, JsonObject json) { }

    /** The linux/arm64 manifest a tag or digest leads to. */
    Manifest manifest(String version) throws IOException, InterruptedException {
        for (int depth = 0; depth < 4; depth++) {
            byte[] raw;
            try (InputStream in = get("manifests/" + version)) { raw = document(in); }
            String digest = "sha256:" + HexFormat.of().formatHex(sha256().digest(raw));
            if (version.contains(":") && !version.equals(digest)) throw new IOException("the registry sent another manifest than " + version);
            JsonObject json = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!json.has("manifests")) return new Manifest(digest, json);
            version = null;
            for (JsonElement m : json.getAsJsonArray("manifests")) {
                JsonObject p = m.getAsJsonObject().getAsJsonObject("platform");
                if (p != null && p.get("os").getAsString().equals("linux") && p.get("architecture").getAsString().equals("arm64")) {
                    version = digest(m.getAsJsonObject());
                    break;
                }
            }
            if (version == null) throw new IOException("the image has no linux/arm64 variant");
        }
        throw new IOException("image indexes nested too deeply");
    }

    static String digest(JsonObject descriptor) throws IOException {
        String d = descriptor.get("digest").getAsString();
        if (!DIGEST.matcher(d).matches()) throw new IOException("unsupported digest " + d);
        return d;
    }

    byte[] document(String digest) throws IOException, InterruptedException {
        try (InputStream in = blob(digest)) {
            byte[] b = document(in);
            in.read(); // the end, where the digest is checked
            return b;
        }
    }

    private static byte[] document(InputStream in) throws IOException {
        byte[] b = in.readNBytes(MAX_DOCUMENT + 1);
        if (b.length > MAX_DOCUMENT) throw new IOException("an oversized image document");
        return b;
    }

    /** A blob, whose digest is checked at its end. */
    InputStream blob(String digest) throws IOException, InterruptedException {
        return new Verified(get("blobs/" + digest), digest);
    }

    /** Fails at the end of the stream if the content is not what the digest names. */
    static final class Verified extends FilterInputStream {
        private final MessageDigest sha = sha256();
        private final String digest;
        private boolean done;
        /** Thrown again by every later read: GZIPInputStream drops what a read after its last member throws. */
        private IOException wrong;

        Verified(InputStream in, String digest) {
            super(in);
            this.digest = digest;
        }

        @Override public int read() throws IOException {
            byte[] b = new byte[1];
            return read(b, 0, 1) < 0 ? -1 : b[0] & 255;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (wrong != null) throw wrong;
            int n = in.read(b, off, len);
            if (n > 0) sha.update(b, off, n);
            if (n < 0 && !done) {
                done = true;
                String got = "sha256:" + HexFormat.of().formatHex(sha.digest());
                if (!got.equals(digest)) throw wrong = new IOException("content does not match its digest: " + digest + ", got " + got);
            }
            return n;
        }

        // GZIPInputStream takes 0 for the end, and would drop the later members of a layer made of several.
        @Override public int available() { return done ? 0 : 1; }
        @Override public long skip(long n) throws IOException { return read(new byte[(int) Math.min(n, 8192)]); }
        @Override public boolean markSupported() { return false; }
    }

    static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private InputStream get(String path) throws IOException, InterruptedException {
        boolean local = host.matches("(localhost|127\\.0\\.0\\.1)(:\\d+)?");
        URI base = URI.create((local ? "http" : "https") + "://" + host + "/v2/" + repository + "/" + path), uri = base;
        for (int tries = 0; tries < 8; tries++) {
            var request = HttpRequest.newBuilder(uri).header("Accept", TYPES);
            if (authorization != null && uri == base) request.header("Authorization", authorization);
            var response = Http.CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            if (status == 200) return response.body();
            String text;
            try (InputStream body = response.body()) { text = new String(body.readNBytes(500), StandardCharsets.UTF_8); }
            var location = response.headers().firstValue("Location");
            if (status >= 301 && status <= 308 && location.isPresent()) {
                uri = uri.resolve(location.get());
                if (!local && !"https".equals(uri.getScheme())) throw new IOException("the registry redirects to an insecure address");
            } else if (status == 401 && authorization == null && uri == base) {
                authorization = authorize(response.headers().firstValue("WWW-Authenticate").orElse(""), local);
            } else if (status == 401 || status == 403 || status == 404) {
                throw new IOException(missing("HTTP " + status));
            } else {
                throw new IOException("HTTP " + status + " from " + uri.getHost() + ": " + text.strip());
            }
        }
        throw new IOException("too many redirects");
    }

    private String missing(String why) {
        return loggedIn ? "no such image, or the docker login for " + host + " may not read it (" + why + ")"
                : "no such public image (" + why + "); for a private one, use docker login";
    }

    /** What the registry asks for: the docker login itself, or a token from the service it names, for that login or for nobody. */
    private String authorize(String challenge, boolean local) throws IOException, InterruptedException {
        Login login = Login.find(host);
        loggedIn = login != null;
        if (challenge.regionMatches(true, 0, "Basic", 0, 5)) {
            if (login == null || login.user() == null) throw new IOException("the registry needs a login: use docker login " + host);
            return login.basic();
        }
        String realm = null, service = "";
        for (Matcher m = FIELD.matcher(challenge); m.find(); ) {
            if (m.group(1).equals("realm")) realm = m.group(2);
            if (m.group(1).equals("service")) service = m.group(2);
        }
        if (!challenge.regionMatches(true, 0, "Bearer ", 0, 7) || realm == null || !local && !realm.startsWith("https://"))
            throw new IOException("the registry asks for an unsupported kind of login");
        String query = "service=" + encode(service) + "&scope=" + encode("repository:" + repository + ":pull");
        HttpRequest.Builder request;
        if (login != null && login.user() == null) { // an identity token
            request = HttpRequest.newBuilder(URI.create(realm)).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(query + "&client_id=linuccino&grant_type=refresh_token&refresh_token=" + encode(login.secret())));
        } else {
            request = HttpRequest.newBuilder(URI.create(realm + (realm.contains("?") ? "&" : "?") + query));
            if (login != null) request.header("Authorization", login.basic());
        }
        var response = Http.CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        if (login != null && (status == 400 || status == 401 || status == 403))
            throw new IOException("the docker login for " + host + " was refused (HTTP " + status + "): use docker login again");
        if (status != 200) throw new IOException(missing("HTTP " + status + " for a token"));
        JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
        return "Bearer " + json.get(json.has("token") ? "token" : "access_token").getAsString();
    }

    private static String encode(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
}
