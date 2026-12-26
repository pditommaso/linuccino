"""Runs in a guest: a hot load-exclusive/store-exclusive loop walks over pages that a fork has just made copy-on-write. A wrong one never ends."""
import ctypes, mmap, os, struct
SIZE, STEP = 100 * 4096, 64
code, data = mmap.mmap(-1, 4096, prot=7), mmap.mmap(-1, SIZE, flags=mmap.MAP_PRIVATE | mmap.MAP_ANONYMOUS)
at = [ctypes.addressof(ctypes.c_char.from_buffer(m)) for m in (code, data)]
back = lambda n: (-n & 0x7ffff) << 5
for i, (load, store) in enumerate(((0xc85ffc02, 0xc803fc02), (0xc87f9002, 0xc8239002), (0x887f9002, 0x88239002))): # LDAXR, LDAXP, LDAXP of words
    # loop: load x2,[x0] ; 40 x nop ; add x2,x2,#1 ; store w3,x2,[x0] ; cbnz w3,loop ; add x0,x0,#64 ; subs x1,x1,#1 ; b.ne loop ; ret
    # The nops keep the emulator, which ends each time slice, from running a load and its store in one go: that would hide a fault.
    code[256 * i:256 * i + 192] = struct.pack("<48I", load, *[0xd503201f] * 40, 0x91000442, store, 0x35000003 | back(43), 0x91010000, 0xf1000421, 0x54000001 | back(46), 0xd65f03c0)
    walk = ctypes.CFUNCTYPE(None, ctypes.c_long, ctypes.c_long)(at[0] + 256 * i)
    right = lambda n: data[::STEP] == bytes([n]) * (SIZE // STEP)
    data[:] = bytes(SIZE)
    for n in range(1, 21):
        child = os.fork() if n > 10 else 1 # hot by then
        walk(at[1], SIZE // STEP)
        if child == 0: os._exit(not right(n))
        assert right(n) and (n <= 10 or os.wait()[1] == 0)
    print("exclusive", i, "ok", flush=True)
