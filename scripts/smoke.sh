#!/bin/bash
# End-to-end checks, run side by side. The run-* ones pull small images from Docker Hub. Exit 0 when all pass. Logs in build/smoke-*.log
# JOBS: how many machines at once (6); LIMIT: seconds for each of the first ones (100).
cd "$(dirname "$0")/.."
check() { # name, expected text, guest command, linuccino options...
  local n=$1 want=$2 cmd=$3; shift 3
  python3 scripts/drive.py "${LIMIT:-100}" "$cmd" 'sudo poweroff || poweroff' -- ./linuccino "$@" > "build/smoke-$n.log" 2>&1
  if grep -aqF -- "$want" "build/smoke-$n.log" && grep -aq 'reboot: Power down' "build/smoke-$n.log"
  then echo "ok   $n"; else echo "FAIL $n (build/smoke-$n.log)"; return 1; fi
}
container() { # name, expected stdout and exit status, run arguments... (stdin goes to the program)
  local n=$1 want=$2; shift 2
  local machine=; [ "$1" = --native ] && { machine=$1; shift; }
  local got; got=$(./linuccino $machine run "$@" 2> "build/smoke-$n.log"; echo "rc=$?")
  if [ "$got" = "$want" ]; then echo "ok   $n"; else echo "FAIL $n: $got (build/smoke-$n.log)"; return 1; fi
}
SHA=2daeb1f36095b44b318410b3f4e8b5d989dcc7bb023d1426c492dab0a3053e74
HASH='dd if=/dev/zero bs=1M count=8 2>/dev/null | sha256sum'
started() { pids+=($!); while [ "$(jobs -rp | wc -l)" -ge "${JOBS:-6}" ]; do sleep 0.2; done; }
rc=0; A="--disk assets/alpine.erofs"; pids=()
check base "$SHA" "$HASH" & started
check base-nojit "$SHA" "$HASH" --no-jit & started
check base-wasm-jit "$SHA" "$HASH" --wasm-jit & started
check platform-threads "$SHA" "$HASH" --platform-threads & started
check alpine-go-app 'http: served over TCP' 'sudo tar xf /dev/wdb -C /tmp; /tmp/hello' $A --disk assets/hello.tar & started
[ -f assets/debian.erofs ] && { check debian-perl 'perl 5000050000' 'perl -e '\''$s+=$_ for 1..100000; print "perl $s\n"'\' --disk assets/debian.erofs --mem 512 & started; }
for p in "${pids[@]}"; do wait "$p" || rc=1; done; pids=()
container run-user-env $'65534 /srv/x v\nrc=0' -u nobody -w /srv/x -e A=v alpine sh -c 'echo $(id -u) $PWD $A; echo noise >&2' < /dev/null & started
container run-exit $'rc=7' alpine sh -c 'exit 7' < /dev/null & started
container run-not-found $'rc=127' alpine nope < /dev/null & started
head -c 1000000 /dev/urandom > build/random; sum=$(shasum -a 256 < build/random)
container run-binary-stdin "$sum"$'\nrc=0' alpine sha256sum < build/random & started
for p in "${pids[@]}"; do wait "$p" || rc=1; done; pids=()
# Machines from one snapshot: used in every mode, the host's date, random numbers of their own, and booting still works.
snap() { ./linuccino -v "$@" run alpine sh -c 'cat /proc/sys/kernel/random/uuid; date -u +day-%F' < /dev/null 2>&1; }
snap > build/smoke-snap-1.log & snap > build/smoke-snap-2.log & snap --no-jit > build/smoke-snap-3.log & snap --wasm-jit > build/smoke-snap-4.log &
snap --no-snapshot > build/smoke-snap-boot.log & wait
if [ "$(cat build/smoke-snap-[1-4].log | grep -c 'snapshot loaded')" = 4 ] && grep -q booting build/smoke-snap-boot.log &&
  [ "$(cat build/smoke-snap-*.log | grep -c "day-$(date -u +%F)")" = 5 ] && [ "$(cat build/smoke-snap-*.log | grep -E '^[0-9a-f-]{36}$' | sort -u | wc -l)" -eq 5 ]
then echo "ok   snapshot"; else echo "FAIL snapshot (build/smoke-snap-*.log)"; rc=1; fi
python3 scripts/login_test.py || rc=1
python3 scripts/host_test.py || rc=1
# Code that changes while hot, and memory instructions: the translator against the emulator. Also with room for so few units
# that they are dropped all the time.
code() { ./linuccino "$@" run python:3.13-alpine python -uc "import base64,gzip;exec(gzip.decompress(base64.b64decode('$(gzip -c scripts/guest_code.py | base64 | tr -d '\n')')))" < /dev/null 2> /dev/null; }
code --no-jit > build/smoke-code-want.log & code > build/smoke-code.log &
JAVA_OPTS='-Dlinuccino.direct.units=64 -Dlinuccino.direct.waiting=2' code > build/smoke-code-few.log & wait
if grep -q '^memory: 145 ' build/smoke-code.log && grep -q '^smc bad: 0 ' build/smoke-code.log && grep -q '^remap bad: 0 ' build/smoke-code.log &&
  grep -q '^zero register bad: 0$' build/smoke-code.log && cmp -s build/smoke-code.log build/smoke-code-want.log &&
  cmp -s build/smoke-code-few.log build/smoke-code-want.log
then echo "ok   guest-code"; else echo "FAIL guest-code (build/smoke-code.log)"; rc=1; fi
container guest-atomic $'exclusive 0 ok\nexclusive 1 ok\nexclusive 2 ok\nrc=0' -v scripts/guest_atomic.py:/t.py:ro python:3.13-alpine timeout "${LIMIT:-100}" python /t.py < /dev/null || rc=1
# Every other instruction, on random operands.
fuzz=$(JAVA_OPTS='-Dlinuccino.direct.check=true -Dlinuccino.direct.fuzz=50000' ./linuccino run alpine true < /dev/null 2>&1)
case "$fuzz" in *' 0 wrong, 0 undefined;'*) echo "ok   fuzz";; *) echo "FAIL fuzz: $fuzz"; rc=1;; esac
# --native: the same programs as machine code, then random instructions and broken code; or, elsewhere, a clear refusal.
native() { JAVA_OPTS="-Dlinuccino.arm.fuzz=$1 -Dlinuccino.arm.seed=${2:-1}" ./linuccino --native run alpine true < /dev/null 2>&1; }
case "$(uname -m)" in
  arm64|aarch64)
    code --native > build/smoke-code-native.log & native 50000 > build/smoke-native-1.log & native 50000 2 > build/smoke-native-2.log &
    container native-atomic $'exclusive 0 ok\nexclusive 1 ok\nexclusive 2 ok\nrc=0' --native -v scripts/guest_atomic.py:/t.py:ro python:3.13-alpine timeout "${LIMIT:-100}" python /t.py < /dev/null & atomic=$!
    out=$(./linuccino -v --native run node:22-alpine node -e 'console.log(6*7, require("crypto").createHash("sha256").update("x").digest("hex").slice(0,8))' < /dev/null 2>&1)
    hostile() { ./linuccino "$1" run -v scripts/guest_hostile.py:/t.py:ro python:3.13-alpine python -u /t.py < /dev/null 2>&1; }
    hostile --native > build/smoke-hostile.log & hostile --no-jit > build/smoke-hostile-want.log &
    wait $atomic || rc=1; wait
    if [ "$(wc -l < build/smoke-hostile.log)" -eq 44 ] && cmp -s build/smoke-hostile.log build/smoke-hostile-want.log; then echo "ok   native-hostile"; else echo "FAIL native-hostile (build/smoke-hostile.log)"; rc=1; fi
    if cmp -s build/smoke-code-native.log build/smoke-code-want.log; then echo "ok   native-code"; else echo "FAIL native-code (build/smoke-code-native.log)"; rc=1; fi
    case "$out" in *'42 2d711642'*' 0 units not proved safe'*) echo "ok   native-node";; *) echo "FAIL native-node: $out"; rc=1;; esac
    if [ "$(cat build/smoke-native-[12].log | grep -c ' 0 wrong;.* 0 not proved safe')" = 2 ] && [ "$(cat build/smoke-native-[12].log | grep -c 'refused all of')" = 2 ]
    then echo "ok   native-fuzz"; else echo "FAIL native-fuzz (build/smoke-native-*.log)"; rc=1; fi;;
  *) case "$(native 1)" in *'--native needs macOS or Linux on arm64'*) echo "ok   native-refused";; *) echo "FAIL native-refused"; rc=1;; esac;;
esac
exit $rc
