package io.github.leset0ng.hyperpodsxl.hook;

/** One producer inside motionLock, one pose handler. No Binder work under a lock. */
final class LatestPose {
    private boolean queued, valid;
    private long captured, generation;
    private float x, y, z;

    // The handler owns the output. Producers never mutate this copy during IPC.
    static final class Snapshot {
        long captured, generation;
        final float[] vector = new float[3];
    }

    synchronized boolean publish(long time, long session, double[] vector) {
        captured = time;
        generation = session;
        x = (float)vector[0];
        y = (float)vector[1];
        z = (float)vector[2];
        valid = true;
        if (queued) return false;
        queued = true;
        return true;
    }

    synchronized boolean take(Snapshot out) {
        queued = false;
        if (!valid) return false;
        valid = false;
        out.captured = captured;
        out.generation = generation;
        out.vector[0] = x;
        out.vector[1] = y;
        out.vector[2] = z;
        return true;
    }

    // A queued task can service the next generation after stop/start.
    synchronized void clear() { valid = false; }
    synchronized void rejected() { queued = valid = false; }
}
