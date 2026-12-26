package linuccino.arm;

import java.lang.foreign.*;
import java.lang.invoke.VarHandle;
import java.util.function.IntFunction;
import run.endive.runtime.*;
import run.endive.runtime.Memory;
import run.endive.wasm.types.*;

/** The guest's memory outside the Java heap, so that machine code can reach it. */
public final class NativeMemory implements Memory {
    private static final VarHandle L = ValueLayout.JAVA_LONG_UNALIGNED.varHandle(), I = ValueLayout.JAVA_INT_UNALIGNED.varHandle(),
            S = ValueLayout.JAVA_SHORT_UNALIGNED.varHandle(), B = ValueLayout.JAVA_BYTE.varHandle();
    private final MemorySegment m;
    private final int pages;
    private DataSegment[] segments;

    public NativeMemory(int pages) {
        this.pages = pages;
        m = MemorySegment.ofAddress(Host.map((long) pages << 16)).reinterpret((long) pages << 16);
    }
    long size() { return m.byteSize(); }
    public long address() { return m.address(); }

    @Override public int pages() { return pages; }
    @Override public int grow(int n) { return n == 0 ? pages : -1; }
    @Override public int initialPages() { return pages; }
    @Override public int maximumPages() { return pages; }
    @Override public boolean shared() { return false; }
    @Override public Object lock(int at) { return this; }
    @Override public int waitOn(int at, int v, long t) { throw new UnsupportedOperationException(); }
    @Override public int waitOn(int at, long v, long t) { throw new UnsupportedOperationException(); }
    @Override public int notify(int at, int n) { return 0; }
    @Override public void initialize(Instance instance, DataSegment[] all) {
        segments = all;
        for (DataSegment s : all)
            if (s instanceof ActiveDataSegment a) {
                byte[] b = a.bytes();
                write((int) ConstantEvaluators.computeConstantValue(instance, a.offsetInstructions())[0], b, 0, b.length);
            }
    }
    @Override public void initPassiveSegment(int segment, int to, int from, int n) { write(to, segments[segment].bytes(), from, n); }
    @Override public void drop(int segment) { segments[segment] = PassiveDataSegment.EMPTY; }
    @Override public void write(int at, byte[] b, int off, int n) { MemorySegment.copy(b, off, m, ValueLayout.JAVA_BYTE, at, n); }
    @Override public byte[] readBytes(int at, int n) {
        byte[] b = new byte[n];
        MemorySegment.copy(m, ValueLayout.JAVA_BYTE, at, b, 0, n);
        return b;
    }
    @Override public byte read(int at) { return (byte) B.get(m, (long) at); }
    @Override public void writeByte(int at, byte v) { B.set(m, (long) at, v); }
    @Override public short readShort(int at) { return (short) S.get(m, (long) at); }
    @Override public long readU16(int at) { return readShort(at) & 0xffffL; }
    @Override public void writeShort(int at, short v) { S.set(m, (long) at, v); }
    @Override public int readInt(int at) { return (int) I.get(m, (long) at); }
    @Override public void writeI32(int at, int v) { I.set(m, (long) at, v); }
    @Override public long readLong(int at) { return (long) L.get(m, (long) at); }
    @Override public void writeLong(int at, long v) { L.set(m, (long) at, v); }
    @Override public void writeF32(int at, float v) { writeI32(at, Float.floatToRawIntBits(v)); }
    @Override public long readF32(int at) { return readInt(at); }
    @Override public float readFloat(int at) { return Float.intBitsToFloat(readInt(at)); }
    @Override public void writeF64(int at, double v) { writeLong(at, Double.doubleToRawLongBits(v)); }
    @Override public double readDouble(int at) { return Double.longBitsToDouble(readLong(at)); }
    @Override public long readF64(int at) { return readLong(at); }
    @Override public void zero() { m.fill((byte) 0); }
    @Override public void fill(byte v, int from, int to) { m.asSlice(from, to - from).fill(v); }
    @Override public void copy(int to, int from, int n) { MemorySegment.copy(m, from, m, to, n); }
}
