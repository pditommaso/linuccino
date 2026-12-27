"""Runs in a guest: code that is rewritten while hot, and loads, stores and atomics in hot loops. Prints a digest to compare between modes."""
import ctypes, mmap, struct
m = mmap.mmap(-1, 8192, prot=7)
base = ctypes.addressof(ctypes.c_char.from_buffer(m))
def put(at, *ws): m[at:at+4*len(ws)] = struct.pack("<%dI" % len(ws), *ws)
# clear(x0): dc cvau,x0; dsb ish; ic ivau,x0; dsb ish; isb; ret
put(4096, 0xd50b7b20, 0xd5033b9f, 0xd50b7520, 0xd5033b9f, 0xd5033fdf, 0xd65f03c0)
clear = ctypes.CFUNCTYPE(None, ctypes.c_long)(base + 4096)
f = ctypes.CFUNCTYPE(ctypes.c_long, ctypes.c_long)(base)
bad = 0
for v in range(1, 60):
    # mov x1,#0 ; loop: add x1,x1,#v ; subs x0,x0,#1 ; b.ne loop ; mov x0,x1 ; ret
    put(0, 0xd2800001, 0x91000021 | v << 10, 0xf1000400, 0x54ffffc1, 0xaa0103e0, 0xd65f03c0)
    clear(base)
    for n in (1, 50, 100000):
        if f(n) != v * n: bad += 1
print("smc bad:", bad, "of", 59 * 3)
# other code at the same address, by a new mapping only: munmap and mmap tell the kernel, nothing else
libc = ctypes.CDLL(None); libc.mmap.restype = ctypes.c_void_p; libc.mmap.argtypes = [ctypes.c_void_p, ctypes.c_size_t, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_long]
libc.munmap.argtypes = [ctypes.c_void_p, ctypes.c_size_t]
at, bad = libc.mmap(None, 4096, 7, 0x22, -1, 0), 0
g = ctypes.CFUNCTYPE(ctypes.c_long, ctypes.c_long)(at)
for v in range(1, 60):
    libc.munmap(at, 4096)
    if libc.mmap(at, 4096, 7, 0x32, -1, 0) != at: bad += 100
    ctypes.memmove(at, struct.pack("<6I", 0xd2800001, 0x91000021 | v << 10, 0xf1000400, 0x54ffffc1, 0xaa0103e0, 0xd65f03c0), 24)
    for n in (1, 50, 100000):
        if g(n) != v * n: bad += 1
print("remap bad:", bad, "of", 59 * 3)
# branches on the zero register, hot: cbz xzr, cbnz xzr, cbz wzr, tbz xzr, tbnz xzr; each over "mov x0,#2", after "mov x0,#1"
bad, h = 0, ctypes.CFUNCTYPE(ctypes.c_long)(base)
for w, want in ((0xb400005f, 1), (0xb500005f, 2), (0x3400005f, 1), (0x3618005f, 1), (0x3718005f, 2)):
    put(0, 0xd2800020, w, 0xd2800040, 0xd65f03c0); clear(base)
    bad += sum(h() != want for i in range(6000))
print("zero register bad:", bad)

# every memory instruction below, 20,000 times each
def pair(op, a, b, at): return op | at // 8 << 15 | b << 10 | 9 << 5 | a
PRE = [0xaa0003e9, pair(0xa9400000, 2, 3, 0), pair(0xa9400000, 4, 5, 16)] + [0x3dc00000 | (2 + i) << 10 | 9 << 5 | i for i in range(6)] \
    + [0xd2800006, 0xd280000a | 20000 << 5]
POST = [0xcb090021, pair(0xa9000000, 1, 2, 0), pair(0xa9000000, 4, 6, 16)] + [0x3d800000 | (2 + i) << 10 | 9 << 5 | i for i in range(6)] + [0xd65f03c0]
ops = []
for size in range(4):
    z = size << 30
    for op in list(range(8)) + [8]: ops.append(z | 0x38e00000 | 2 << 16 | op << 12 | 1 << 5 | 4)      # LDADDAL.. SWPAL w2/x2 -> x4
    ops += [z | 0x08e0fc00 | 4 << 16 | 1 << 5 | 2]                                                    # CASAL x4, x2
    ops += [z | 0x3d400400 | 1 << 5 | 0, z | 0x3d000400 | 1 << 5 | 1]                                 # LDR, STR b/h/s/d
    ops += [z | 0x3c401400 | 1 << 5 | 0, z | 0x3c001c00 | 1 << 5 | 2]                                 # post, pre index
    ops += [z | 0x38400400 | 3 << 12 | 1 << 5 | 4, z | (0x38c00400 if size < 2 else 0x38800400) | 5 << 12 | 1 << 5 | 4 if size < 3 else 0xf9400424]
    ops += [0x4d40c000 | size << 10 | 1 << 5 | 3, 0x0ddfc000 | size << 10 | 1 << 5 | 3]               # LD1R
    ops += [z | 0x085ffc00 | 1 << 5 | 4, z | 0x08dffc00 | 1 << 5 | 4, z | 0x089ffc00 | 1 << 5 | 2]    # LDAXR, LDAR, STLR
for q in (0, 1 << 30):
    for opc in (7, 10, 6, 2):
        ops += [q | 0x0c400000 | opc << 12 | 1 << 5, q | 0x0c000000 | opc << 12 | 1 << 5 | 2,
                q | 0x0cdf0000 | opc << 12 | 1 << 5, q | 0x0c9f0000 | opc << 12 | 1 << 5 | 1, q | 0x0cc50000 | opc << 12 | 1 << 5]
for sz in (0x2d, 0x6d, 0xad):
    ops += [sz << 24 | 0x400000 | 1 << 15 | 1 << 10 | 1 << 5, sz << 24 | 1 << 15 | 3 << 10 | 1 << 5 | 2,
            (sz - 1) << 24 | 0xc00000 | 1 << 15 | 1 << 10 | 1 << 5, sz << 24 | 0x800000 | 1 << 15 | 3 << 10 | 1 << 5 | 2]
ops += [0x3dc00400 | 1 << 5, 0x3d800400 | 1 << 5 | 1, 0x3cc10420, 0x3c9f0c21, 0xd50b7421, 0xd53b00e4, 0xa9400c24 & ~0x7c00 | 6 << 10, 0x69400024 | 6 << 10, 0xf9800020]
import hashlib, random
random.seed(7); total = hashlib.sha256(); each = []
for w in ops:
    code = PRE + [0x91000121 | 256 << 10, w, 0x8b030042, 0x8b0400c6, 0xf100054a, 0x54ffff61] + POST
    put(0, *code); clear(base)
    ctx = (ctypes.c_char * 1088)(); at = -ctypes.addressof(ctx) & 63
    ctx[at:at + 1024] = random.randbytes(4) + bytes(4) + random.randbytes(1016)
    f(ctypes.addressof(ctx) + at)
    d = hashlib.sha256(ctx[at:at + 1024]).hexdigest(); total.update(d.encode()); each.append("%08x:%s" % (w, d[:6]))
import sys
if "-v" in sys.argv: print("\n".join(each))
print("memory:", len(ops), total.hexdigest()[:16])
