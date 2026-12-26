"""Pulls a private image from a registry on this machine with each kind of docker login. Exit 0 when all is well."""
import base64, gzip, hashlib, http.server, io, json, os, shutil, subprocess, sys, tarfile, tempfile, threading, urllib.parse

os.chdir(os.path.dirname(os.path.abspath(__file__)) + "/..")
BASIC = "Basic " + base64.b64encode(b"ann:s3cret:x").decode()
sha = lambda b: "sha256:" + hashlib.sha256(b).hexdigest()
tar = io.BytesIO()
with tarfile.open(fileobj=tar, mode="w") as t:
    f = tarfile.TarInfo("file"); f.size = 2; t.addfile(f, io.BytesIO(os.urandom(2)))
layer = gzip.compress(tar.getvalue())
config = json.dumps({"os": "linux", "architecture": "arm64", "config": {"Cmd": ["/nope"]}, "rootfs": {"type": "layers", "diff_ids": [sha(tar.getvalue())]}}).encode()
manifest = json.dumps({"schemaVersion": 2, "config": {"digest": sha(config), "size": len(config)}, "layers": [
    {"mediaType": "application/vnd.oci.image.layer.v1.tar+gzip", "digest": sha(layer), "size": len(layer)}]}).encode()
blobs = {sha(config): config, sha(layer): layer}
leaks = []

def server(handler):
    s = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=s.serve_forever, daemon=True).start()
    return s.server_port

class Base(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def reply(self, status, body=b"", **headers):
        self.send_response(status)
        for k, v in headers.items(): self.send_header(k.replace("_", "-"), v)
        self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)

class Storage(Base): # where the registry redirects to
    def do_GET(self):
        if self.headers.get("Authorization"): leaks.append(self.path)
        self.reply(200, blobs[self.path[1:]])
storage = server(Storage)

class Registry(Base):
    def do_GET(self):
        auth = self.headers.get("Authorization")
        if self.path.startswith("/token"):
            return self.reply(200, b'{"token": "good"}') if auth == BASIC else self.reply(401)
        kind = self.path.split("/")[2]
        if auth != (BASIC if kind == "basic" else "Bearer good"):
            if auth: return self.reply(403)
            ask = 'Basic realm="x"' if kind == "basic" else 'Bearer realm="http://127.0.0.1:%d/token",service="s"' % self.server.server_port
            return self.reply(401, WWW_Authenticate=ask)
        if "/manifests/" in self.path: return self.reply(200, manifest)
        self.reply(307, Location="http://127.0.0.1:%d/%s" % (storage, self.path.rsplit("/", 1)[1]))
    def do_POST(self):
        form = urllib.parse.parse_qs(self.rfile.read(int(self.headers["Content-Length"])).decode())
        ok = form.get("refresh_token") == ["id&token"] and form.get("grant_type") == ["refresh_token"]
        self.reply(200, b'{"access_token": "good"}') if ok else self.reply(401)
host = "127.0.0.1:%d" % server(Registry)

work = tempfile.mkdtemp()
def helper(name, body):
    p = "%s/docker-credential-%s" % (work, name)
    open(p, "w").write('#!/bin/sh\n[ "$1" = get ] && [ "$(cat)" = "%s" ] || exit 1\n%s\n' % (host, body)); os.chmod(p, 0o755)
helper("store", """echo '{"Username": "ann", "Secret": "s3cret:x"}'""")
helper("ident", """echo '{"Username": "<token>", "Secret": "id&token"}'""")
helper("empty", "exit 1")
plain = {"auths": {host: {"auth": BASIC[6:]}}}
wrong = {"auths": {host: {"auth": base64.b64encode(b"ann:s3cret-wrong").decode()}}}
CASES = [ # name, repository, config, part of the message; None: the image starts
    ("plain, token", "token/a", plain, None), ("plain, basic", "basic/a", plain, None),
    ("store", "token/b", {"auths": {host: {}}, "credsStore": "store"}, None),
    ("helper", "basic/b", {"credHelpers": {host: "store"}}, None),
    ("identity token", "token/c", {"auths": {host: {}}, "credsStore": "ident"}, None),
    ("no login", "token/d", {}, "use docker login"), ("no login, basic", "basic/d", {}, "use docker login"),
    ("wrong login", "token/e", wrong, "was refused"), ("wrong login, basic", "basic/e", wrong, "may not read it"),
    ("another host's", "token/f", {"auths": {"example.com": {"auth": BASIC[6:]}}}, "use docker login"),
    ("broken helper", "token/g", {"credHelpers": {host: "empty"}}, "has none"),
    ("no such helper", "token/h", {"credHelpers": {host: "nowhere"}}, "cannot run"),
]
failed = 0
for i, (name, repository, conf, message) in enumerate(CASES):
    d = "%s/%d" % (work, i); os.mkdir(d); json.dump(conf, open(d + "/config.json", "w"))
    r = subprocess.run(["./linuccino", "run", host + "/" + repository], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=180,
                       env=dict(os.environ, DOCKER_CONFIG=d, PATH=work + ":" + os.environ["PATH"]))
    out = r.stdout + r.stderr
    good = r.returncode == 127 if message is None else r.returncode == 125 and message in out
    if not good or "s3cret" in out or "id&token" in out: failed += 1; print("FAIL login: %s: rc=%d %s" % (name, r.returncode, out))
def pulled(name, message, *options): # the first image again, without a login
    global failed
    r = subprocess.run(["./linuccino", "run", *options, host + "/" + CASES[0][1]], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=180,
                       env=dict(os.environ, DOCKER_CONFIG=work))
    if r.returncode != 127 or (message in r.stderr) != bool(options): failed += 1; print("FAIL login: %s: rc=%d %s" % (name, r.returncode, r.stderr))
pulled("cached, not asked", "using the cached image")
pulled("cached, asked", "using the cached image", "--pull", "always")
if leaks: failed += 1; print("FAIL login: sent to the storage: %s" % leaks)
shutil.rmtree(work)
for f in os.listdir("cache"): # what this test pulled
    if host.replace(":", "_") in f or sha(manifest)[7:] in f: os.remove("cache/" + f)
print("ok   login" if not failed else "%d failed" % failed); sys.exit(failed != 0)
