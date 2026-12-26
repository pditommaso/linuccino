#!/bin/bash
# usage: scripts/bench.sh LABEL command...   (shell loop, hashing, fork+exec; each twice, the first run warms the JIT)
cd "$(dirname "$0")/.."; n=$1; shift
LOOP='i=0; while [ $i -lt 20000 ]; do i=$((i+1)); done; echo $i'
HASH='dd if=/dev/zero bs=1M count=8 2>/dev/null | sha256sum'
FORK='i=0; while [ $i -lt 300 ]; do /bin/busybox true; i=$((i+1)); done; echo $i'
python3 scripts/drive.py "${LIMIT:-60}" "$LOOP" "$LOOP" "$HASH" "$HASH" "$FORK" "$FORK" -- "$@" 2>&1 | grep -a '^\[drive\]' | sed "s|^|$n |" | cut -c1-90
