package linuccino;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;

/**
 * Kernel tasks as JVM threads. The kernel wants every task on a stack of its own that it can
 * suspend and resume (JSPI in a JS host). Here each task is one thread, and exactly one runs at a
 * time: a switch hands control to the next thread, then parks this one.
 */
final class Tasks {
    /** Unwinds the stack of a task that never runs again. */
    static final class Dropped extends RuntimeException {
        Dropped() { super(null, null, false, false); }
    }

    private static final class Parked {
        final Thread thread = Thread.currentThread();
        volatile boolean ready;
        volatile boolean dropped;
        long last;

        long await() {
            while (!ready) LockSupport.park(this);
            if (dropped) throw new Dropped();
            return last;
        }
        void resume(long prev) { last = prev; ready = true; LockSupport.unpark(thread); }
        void drop() { dropped = true; ready = true; LockSupport.unpark(thread); }
    }

    interface Entry { void run(long prev, long next); }

    private final Map<Long, Parked> parked = new ConcurrentHashMap<>();
    private final Thread.Builder threads;
    private final Entry retFromFork;
    long switches;

    Tasks(boolean virtual, Entry retFromFork) {
        this.threads = virtual ? Thread.ofVirtual() : Thread.ofPlatform().daemon().stackSize(16L << 20);
        this.retFromFork = retFromFork;
    }

    Thread start(Runnable r) {
        return threads.start(() -> {
            try { r.run(); } catch (Dropped e) { /* the task is gone */ }
        });
    }

    long switchTo(long prev, long next, boolean isNew, boolean prevDead) {
        switches++;
        Parked me = null;
        if (!prevDead) parked.put(prev, me = new Parked());
        if (isNew) {
            Parked stale = parked.remove(next);
            if (stale != null) stale.drop();
            start(() -> retFromFork.run(prev, next));
        } else {
            Parked p = parked.remove(next);
            if (p == null) throw new IllegalStateException("switch to unknown task 0x" + Long.toHexString(next));
            p.resume(prev);
        }
        if (prevDead) throw new Dropped();
        return me.await();
    }
}
