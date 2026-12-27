# Usage

How to start is in the [README](../README.md).

## Examples

```sh
# A container that prints and ends
./linuccino run hello-world

# An interactive shell; `exit` ends it
./linuccino run alpine

# A one-liner in Python
./linuccino run python:3.13-alpine python -c 'import sys; print(sys.version)'

# Environment, user, directory, pipes and exit status, as with docker
./linuccino run -e NAME=you -u nobody -w /tmp alpine sh -c 'echo "hi $NAME, I am $(id -un) in $PWD"'
echo hello | ./linuccino run alpine sha256sum
./linuccino run alpine sh -c 'exit 7'; echo $?

# A Redis server and its client, in one machine
./linuccino run redis:7-alpine sh -c \
  'redis-server --save "" --daemonize yes >/dev/null; sleep 2; redis-cli set k v; redis-cli get k'

# nginx, asked from inside
./linuccino run nginx:alpine sh -c 'nginx && wget -qO- http://localhost | grep title'

# The internet, a directory of the host, and a published port (http://localhost:8080)
./linuccino run alpine wget -qO- http://example.com
./linuccino run curlimages/curl -s https://example.com
./linuccino run -v "$PWD":/src -w /src alpine ls -l
./linuccino run -p 8080:80 -v "$PWD":/usr/share/nginx/html:ro nginx:alpine
```

To run a coding agent, see [Coding agents](#coding-agents).

## Options

Run options are `-e`, `-u`, `-w`, `-v`, `-p`, `--network`, `--entrypoint` and `--pull`, before the image. Machine options such as `--mem MIB` and `--no-jit`
go before `run`; `-h` lists them. Exit status 125 means Linuccino failed, 126 and 127 that the program could not be
started or found. If a guest hangs on a terminal, use `pkill -f linuccino.Main` from another one: Ctrl-C goes to the guest.

Two limits are machine options too. `--timeout SECONDS` stops the machine after that time, with exit status 124. `--volume-quota MIB` is what
the container may add to all its volumes together: beyond it, writing fails with "No space left on device", and what it deletes or
shortens counts back. Both are off unless given. What else is limited: see [Security](security.md#limits).

The options that choose how programs run (`--native`, `--wasm-jit`, `--no-jit`) are in [Architecture](architecture.md#modes).

## Network

`run` gives the container the network of this machine, as docker does, with no root and nothing to set up. Names resolve as they do
for Java on the host, so its hosts file and VPN count.

| Option | Effect |
|---|---|
| `-p 8080:80` | port 8080 of this machine leads to port 80 of the container, from this machine only |
| `-p 0.0.0.0:8080:80` | the same, from other machines too |
| `--network none` | no network, and no published ports |

The container can go wherever your own programs can, your local network included, except to `localhost` of the host. IPv4 only, TCP and
UDP; `ping` reaches the gateway, 10.0.2.2, only. Docker publishes to all addresses by default; here you have to ask for it.

## Host directories and volumes

| Option | Effect |
|---|---|
| `-v ./data:/data` | a directory or file of the host, which must exist |
| `-v ./data:/data:ro` | the same, read-only |
| `-v name:/data` | a named volume, kept in `volumes/name` here. A new one starts with what the image has at `/data` |

```sh
./linuccino run -v db:/data redis:7-alpine sh -c 'echo kept > /data/note'
./linuccino run -v db:/data alpine cat /data/note
rm -r volumes/db        # deletes it
```

- What the guest writes is a file of yours, shown as root's in the guest. Another owner set there is noted in an extended
  attribute, `linuccino.owner`, and the host's owner stays.
- Links are resolved in the guest, so a link never leads out of the directory. Files, directories and links only: no sockets or pipes.
- A file never becomes setuid or setgid on the host: `chmod` leaves those two bits out.
- Changes on the host show in the guest after up to a second, but do not trigger its file watchers.
- `-v` before `run` is something else: it prints timings.

## Coding agents

An agent runs commands that a model wrote. In a container it sees the directory you give it, not the rest of your files. There are two images
ready to use. The agent gets the current directory, and can change it.

### fx

[fx](https://github.com/vercel-labs/fx) is a small agent: one static program, which starts in half a second without `--native`. Its authors call it
experimental. The image has bash and git for its commands, and settings for [OpenRouter](https://openrouter.ai), OpenAI and Anthropic. It uses
OpenRouter, with Claude Sonnet, unless told otherwise:

```sh
# An interactive session; /quit ends it
./linuccino run -v "$PWD":/work -e OPENROUTER_API_KEY ghcr.io/pditommaso/linuccino-fx

# One task, then exit
./linuccino run -v "$PWD":/work -e OPENROUTER_API_KEY ghcr.io/pditommaso/linuccino-fx \
  ask 'fix the typos in the documentation'
```

A shell function makes that shorter, and a volume for fx's home keeps the sessions. Use it in the directory of Linuccino, or put
the full path in place of `$PWD/linuccino` to use it in any project:

```sh
fxbox() {
  "$PWD/linuccino" run -v fx-home:/root/.fx -v "$PWD":/work -e OPENROUTER_API_KEY \
    ghcr.io/pditommaso/linuccino-fx "$@"
}

fxbox ask 'explain this project'

# Go on with the last session
fxbox ask --resume last 'write that to OVERVIEW.md'

# The prompt from a pipe
{ echo 'Review this change:'; git diff; } | fxbox ask

# The result as JSON, for a script
fxbox ask --json 'list the TODO comments' | jq -r .final_output
```

Before a command it does not recognise as routine, fx asks the model for a safety check, or asks you in a session. To use another
provider, pass its key and name it:

```sh
./linuccino run -v "$PWD":/work -e OPENAI_API_KEY ghcr.io/pditommaso/linuccino-fx ask --provider openai 'explain this project'
./linuccino run -v "$PWD":/work -e ANTHROPIC_API_KEY ghcr.io/pditommaso/linuccino-fx ask --provider anthropic 'explain this project'
```

To use another model, edit `settings.json` in `volumes/fx-home`, as
[its manual](https://fx.sh/docs/configure-fx/custom-model-connections) says, and pass the key it needs with `-e`.

### Pi

[Pi](https://github.com/earendil-works/pi) shows that a large Node.js program runs too, its interactive screen included. It is also a case
for `--native`, on arm64 hosts: Pi starts in 5 s with it, and in about 40 s without. The image has Node.js and git:

```sh
./linuccino --native --mem 1024 run -v "$PWD":/work -e OPENROUTER_API_KEY ghcr.io/pditommaso/linuccino-pi \
  --provider openrouter --model anthropic/claude-sonnet-5.6

./linuccino --native --mem 1024 run -v "$PWD":/work -e OPENROUTER_API_KEY ghcr.io/pditommaso/linuccino-pi \
  --provider openrouter --model anthropic/claude-sonnet-5.6 -p 'explain this project'
```

For another provider, pass its variable instead, such as `ANTHROPIC_API_KEY`, and name it and its model.
Add `-v pi-home:/root/.pi/agent` to keep settings and sessions.

### Your own image

The commands an agent runs are those of its image. To run the tests of a project, for example, it needs the project's language. Start from one of these, and push the result to a registry:

```dockerfile
FROM ghcr.io/pditommaso/linuccino-fx
RUN apt-get update && apt-get install -y --no-install-recommends make gcc libc6-dev
```

The sources are in [`images/`](../images). `scripts/images.sh` builds them, for arm64 and amd64, and GitHub publishes them when they change.
Linuccino uses the arm64 one on any host; Docker can run either.

### What an agent can still do

- Change or delete anything in the directory you mount. Commit first, or mount it with `:ro`.
- Read the API key you pass, and send data out: it has the internet and your local network.
- With `--native`, the barrier around guest programs is weaker: see [Native mode](native-mode.md).

Linuccino is [not a sandbox for hostile code](security.md).

## Updates, private images and pull limits

As with docker, an image that was pulled before is used as it is, without asking the registry. `run --pull always IMAGE` looks for a
newer one; do that now and then for tags that move, such as `latest`.

`run` uses what `docker login` saved for the image's registry: from `config.json` in `$DOCKER_CONFIG` or `~/.docker`, or from the
credential helper named there (such as the macOS keychain). Without one it pulls anonymously, which Docker Hub limits.
The login goes only to that registry and the token service it names, over HTTPS (plain HTTP only for a registry on
this machine), and is never stored or printed. To pull without it, point `DOCKER_CONFIG` at an empty directory.

## Snapshot: start without booting Linux

`./gradlew build` boots Linux once and saves the machine as `build/linuccino.snapshot`, just before it would take an image.
There is nothing to turn on: every `run` goes on from that file, with any image.

```sh
./linuccino run alpine echo hi                  # uses the snapshot
./linuccino -v run alpine echo hi               # says so: "snapshot loaded", or "booting"
./linuccino --no-snapshot run alpine echo hi    # boots Linux instead, about 0.25 s more
./gradlew snapshot                              # makes it again if the file is gone or its sources changed
```

A snapshot is good for one memory size, 256 MiB unless you say otherwise. With another `--mem`, `run` boots. If you always use
another size, make the snapshot for that one; the next build puts the default back:

```sh
./linuccino --mem 512 --make-snapshot build/linuccino.snapshot
./linuccino --mem 512 run alpine free -m
```

`run` also boots with `--cmdline`, `--kernel` or `--runtime-compile`, and when the file is missing or of another kernel. The
snapshot holds a booted Linux only: you cannot save a machine with your own program in it yet.

## Full distros

Alpine and Debian 13 boot as whole systems, with a shell. `sudo poweroff` ends them:

```sh
./linuccino --disk assets/alpine.erofs
./linuccino --mem 512 --disk assets/debian.erofs
```

To run your own program without an image, build it for linux/arm64 (static is easiest) and pass it in a tar as a second
disk. The Go sample in `guest/hello` is packed that way:

```sh
./linuccino --disk assets/alpine.erofs --disk assets/hello.tar
~ ⇒ sudo tar xf /dev/wdb -C /tmp; /tmp/hello
```
