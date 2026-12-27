#!/usr/bin/env python3
"""Wall time of whole commands, to compare builds and settings: one run at a time, the variants in turn, the median and the best of each.
usage: perf.py freeze DIR                              copy what the launcher needs of this build, to compare with it after a change
       perf.py [-n ROUNDS] [-w NAME,NAME|all] VARIANT...   a variant is LABEL=DIR[@JAVA_OPTS][^LAUNCHER OPTIONS]
example: scripts/perf.py freeze /tmp/before; (change, ./gradlew assemble); scripts/perf.py before=/tmp/before now=. 'big=.@-Dlinuccino.direct.unit=250'
Images come from cache/, so pull them first. Programs that end after one or two seconds show the start, the longer ones translated code."""
import os, re, shutil, statistics, subprocess, sys, time

PY = "python:3.13-alpine"
IMPORTS = ("import json, re, decimal, datetime, argparse, subprocess, asyncio, email, http.client, urllib.request, unittest, "
           "xml.etree.ElementTree, sqlite3, ssl, logging, csv, zipfile, tarfile; print('ok')")
COMPUTE = ("import json\nd={}\nfor i in range(120000): d[str(i)]=[i,i*i,str(i)*2]\ns=json.dumps(d)\nb=json.loads(s)\n"
           "print(len(s), sum(v[0] for v in b.values()))")
FLOAT = "import math\ns=0.0\nfor i in range(1,400000): s+=math.sin(i)*math.sqrt(i)/(i+0.5)\nprint(round(s,6))"
# name: launcher options, run arguments, the output to expect (None: the same from every variant)
WORK = {
    "start":      ([], ["alpine", "true"], ""),
    "sh-loop":    ([], ["alpine", "sh", "-c", "i=0; while [ $i -lt 20000 ]; do i=$((i+1)); done; echo $i"], "20000\n"),
    "sha256":     ([], ["alpine", "sh", "-c", "dd if=/dev/zero bs=1M count=8 2>/dev/null | sha256sum"],
                   "2daeb1f36095b44b318410b3f4e8b5d989dcc7bb023d1426c492dab0a3053e74  -\n"),
    "fork":       ([], ["alpine", "sh", "-c", "i=0; while [ $i -lt 300 ]; do /bin/busybox true; i=$((i+1)); done; echo $i"], "300\n"),
    # The listing has /proc in it, so its length depends on how many threads the guest's init has just then: not compared.
    "files":      ([], ["alpine", "sh", "-c", "find / -xdev -type f | xargs cat 2>/dev/null | wc -c; ls -lR / 2>/dev/null | wc -l >&2"], None),
    "py-hello":   ([], [PY, "python", "-c", "print(1)"], "1\n"),
    "node-hello": ([], ["node:22-alpine", "node", "-e", "console.log(1)"], "1\n"),
    "py-compute": ([], [PY, "python", "-c", COMPUTE], None),
    "py-float":   ([], [PY, "python", "-c", FLOAT], None),
    "py-imports": ([], [PY, "python", "-c", IMPORTS], "ok\n"),
    "pi-start":   ([], ["ghcr.io/pditommaso/linuccino-pi", "--version"], None),
    "nojit-sha":  (["--no-jit"], ["alpine", "sh", "-c", "dd if=/dev/zero bs=1M count=1 2>/dev/null | sha256sum"],
                   "30e14955ebf1352266dc2ff8067e68104607e750abb9d3b36582b8af909fcb58  -\n"),
    "nojit-py":   (["--no-jit"], [PY, "python", "-c", "print(1)"], "1\n"),
}
QUICK = ["start", "sh-loop", "sha256", "fork", "py-hello", "node-hello"]
STATS = re.compile(r"([\d,.]+) M instructions translated, (?:([\d,.]+) M interpreted, )?([\d,.]+) M emulated.*?([\d,.]+) M dispatches")

def freeze(to):
    here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    os.makedirs(os.path.join(to, "build"))
    shutil.copy2(os.path.join(here, "linuccino"), to)
    for f in ["linuccino-0.1.jar", "linuccino.aot", "linuccino.snapshot", "java-home"]: shutil.copy2(os.path.join(here, "build", f), os.path.join(to, "build"))
    shutil.copytree(os.path.join(here, "build", "lib"), os.path.join(to, "build", "lib"), copy_function=shutil.copy2)  # the AOT cache wants the same times
    for d in ["assets", "cache"]: os.symlink(os.path.join(here, d), os.path.join(to, d))

def main():
    a = sys.argv[1:]
    if a[:1] == ["freeze"]: return freeze(a[1])
    rounds, names = 3, QUICK
    while a and a[0].startswith("-"):
        if a[0] == "-n": rounds = int(a[1])
        if a[0] == "-w": names = list(WORK) if a[1] == "all" else a[1].split(",")
        a = a[2:]
    variants = []
    for v in a:
        label, rest = v.split("=", 1)
        rest, _, opts = rest.partition("^")
        d, _, java = rest.partition("@")
        variants.append((label, d, java, opts.split()))
    times, stats, seen = {}, {}, {}
    for r in range(rounds):
        for n in names:
            mode, args, want = WORK[n]
            for label, d, java, opts in variants if r % 2 == 0 else variants[::-1]:  # in turn: what else the host does counts for all alike
                t = time.perf_counter()
                p = subprocess.run(["./linuccino", "-v", *opts, *mode, "run", *args], cwd=d, env=dict(os.environ, JAVA_OPTS=java),
                                   stdin=subprocess.DEVNULL, capture_output=True)
                dt = time.perf_counter() - t
                out, err = p.stdout.decode(errors="replace"), p.stderr.decode(errors="replace")
                ok = p.returncode == 0 and (out == want if want is not None else seen.setdefault(n, out) == out)
                times.setdefault((n, label), []).append(dt if ok else float("nan"))
                m = STATS.search(err)
                if m: stats[(n, label)] = "/".join((x or "-").replace(",", ".") for x in m.groups())
                if not ok: print(f"!! {n} {label}: status {p.returncode}, {out[:200]!r} {err[-400:]!r}", flush=True)
                print(f"   {n:11} {label:14} {dt:7.2f} s", file=sys.stderr, flush=True)
    print(f"{'seconds':11} " + " ".join(f"{l + ', median/best':>24}" for l, *_ in variants) + "   M instructions translated/interpreted/emulated/dispatches")
    for n in names:
        row, ref = f"{n:11} ", statistics.median(times[(n, variants[0][0])])
        for label, *_ in variants:
            ts = times[(n, label)]
            row += f"{statistics.median(ts):9.2f}/{min(ts):6.2f} {statistics.median(ts) / ref * 100:5.0f}% "
        print(row + "  " + stats.get((n, variants[-1][0]), ""))

main()
