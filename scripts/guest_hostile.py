# What a hostile program would try against --native: each in a process of its own, which must end as on a real processor.
import ctypes, os, struct
libc = ctypes.CDLL(None)
libc.mmap.restype = ctypes.c_void_p
libc.mmap.argtypes = [ctypes.c_void_p, ctypes.c_size_t, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_long]
at = libc.mmap(None, 8192, 7, 0x22, -1, 0)
data = libc.mmap(None, 8192, 3, 0x22, -1, 0)
RET = 0xd65f03c0

def case(name, arg, *code):
    pid = os.fork()
    if pid == 0:
        ctypes.memmove(at, struct.pack("<%dI" % (len(code) + 1), *code, RET), 4 * len(code) + 4)
        f = ctypes.CFUNCTYPE(ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong)(at)
        for _ in range(3): r = f(arg, data)
        os.write(1, b"%s: returned %x\n" % (name.encode(), r))
        os._exit(0)
    s = os.waitpid(pid, 0)[1]
    if s: print(name, "signal", s & 127, flush=True)

LOAD, STORE = 0xf9400000, 0xf9000000  # ldr/str x0, [x0]
for bit in 48, 52, 55, 62: # 62 was once the mark of an empty entry in the table of pages
    for low in 0, 0x1000, 0x3fff000, 0xff8: case("load at 1<<%d + %x" % (bit, low), 1 << bit | low, LOAD)
for a in 0, -8, -1 << 40, 0x02000000, 0x02000ff8, 0x0a000000, 0x12000ffc, 1 << 47: case("load at %x" % (a & 2**64 - 1), a & 2**64 - 1, LOAD); case("store at %x" % (a & 2**64 - 1), a & 2**64 - 1, STORE)
case("store to code of libc", ctypes.cast(libc.getpid, ctypes.c_void_p).value, 0xd2800001, 0xf9000001)
# All bits of FPCR, traps for division by zero among them, then 1/0. Then the bits that stay.
case("fpcr traps", 2**64 - 1, 0xd51b4400, 0x1e6e1000, 0x9e6703e1, 0x1e611802, 0xd53b4400, 0xd51b441f, 0x92689000)
case("sm3", 0, 0xce63c004)
case("udf", 0, 0)
case("privileged", 0, 0xd5384100)
case("sve", 0, 0x04200000)
case("same register twice", data, 0xa9400400)
case("misaligned exclusive", data + 1, 0xc85f7c00)
case("far jump", 1 << 62, 0xd61f0000)
case("jump to data", data, 0xd61f0000)
case("jump to 3", 3, 0xd61f0000)
case("brk", 0, 0xd4200000)
