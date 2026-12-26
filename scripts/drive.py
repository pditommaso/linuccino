#!/usr/bin/env python3
"""Run a command, type each line once the shell prompt shows, and time the replies.
usage: drive.py TIMEOUT 'line1' 'line2' ... -- command..."""
import os, re, select, subprocess, sys, time
i = sys.argv.index("--")
limit, lines, cmd = float(sys.argv[1]), sys.argv[2:i], sys.argv[i + 1:]
PROMPT = re.compile(rb"(?:[#$]|\xe2\x87\x92)(\x1b\[[0-9;]*m)? (\x1b\[[0-9;?]*[a-zA-Z])*$")
p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
t0 = last = time.time()
seen, label, times = b"", "to first prompt", []
while time.time() - t0 < limit:
    if select.select([p.stdout], [], [], 0.05)[0]:
        d = os.read(p.stdout.fileno(), 65536)
        if not d: break
        sys.stdout.buffer.write(d); sys.stdout.flush(); seen += d
    elif PROMPT.search(seen[-80:]) and not label.endswith("poweroff"):  # that one ends with the machine
        times.append((label, time.time() - last - 0.05)); seen = b""
        if not lines: break
        label = lines.pop(0); last = time.time()
        p.stdin.write(label.encode() + b"\n"); p.stdin.flush()
else:
    print(f"\n[drive] TIMEOUT waiting on: {label}")
p.kill()
for l, t in times: print(f"\n[drive] {t:7.2f}s  {l}", end="")
print()
