package io.github.leset0ng.hyperpodsxl.hook;

import android.os.Bundle;

/**
 * Current sensor subscription only. Producer and reader already hold motionLock.
 * No allocation or I/O on packet, accepted or vectorReady. No pose history is kept.
 */
final class MotionDiagnostics {
    static final int MAX_AGE_MS = 250; // same cutoff as sendLatestPose
    private long packets, accepted, firstAt, lastAt, vectorIndex, windowStart, windowFirst;
    private int completedRate;

    void reset() {
        packets = accepted = firstAt = lastAt = vectorIndex = windowStart = windowFirst = 0;
        completedRate = -1;
    }

    void packet() { packets++; }

    void accepted(long now) {
        accepted++;
        if (windowFirst == 0 || now < lastAt || now - lastAt > MAX_AGE_MS) {
            firstAt = windowStart = now;
            windowFirst = accepted;
            completedRate = -1;
        }
        lastAt = now;
        long elapsed = now - windowStart;
        if (elapsed >= 1000) {
            completedRate = hz(accepted - windowFirst, elapsed);
            windowStart = now;
            windowFirst = accepted;
        }
    }

    void vectorReady() { vectorIndex = accepted; }

    private static int hz(long intervals, long ms) {
        return (int)((intervals * 1000L + ms / 2) / ms);
    }

    static final class Sample {
        final long timestamp, age, packets, poses;
        final String state;
        final boolean active;
        final int rate, magnitude;
        Sample(long timestamp, long age, long packets, long poses, String state,
               boolean active, int rate, int magnitude) {
            this.timestamp = timestamp;
            this.age = age;
            this.packets = packets;
            this.poses = poses;
            this.state = state;
            this.active = active;
            this.rate = rate;
            this.magnitude = magnitude;
        }
        void write(Bundle out) {
            out.putInt("version", 1);
            out.putLong("timestamp", timestamp);
            out.putLong("age", age);
            out.putLong("packets", packets);
            out.putLong("poses", poses);
            out.putString("motionStatus", state);
            out.putBoolean("motionActive", active);
            out.putInt("rate", rate);
            out.putInt("magnitude", magnitude);
        }
    }

    Sample read(long now, boolean running, boolean forwarding, boolean requested,
                boolean calibrating, boolean stopping, double[] vector) {
        long age = running && accepted > 0 && now >= lastAt ? now - lastAt : -1;
        boolean fresh = !stopping && age >= 0 && age <= MAX_AGE_MS;
        String status = stopping ? "stopping" : !running ? (requested ? "starting" : "idle")
            : accepted == 0 ? "waiting" : !fresh ? "stale" : calibrating ? "calibrating"
            : forwarding ? "tracking" : "receiving";
        int rate = -1;
        if (fresh && lastAt - firstAt >= 250) {
            rate = completedRate >= 0 ? completedRate : hz(accepted - windowFirst, lastAt - windowStart);
        }
        // No direction, raw quaternion, sensor identifiers, device address or packet contents leave this class.
        int magnitude = -1;
        if (fresh && forwarding && vectorIndex == accepted && vector != null && vector.length == 3) {
            double norm = Math.sqrt(vector[0]*vector[0]+vector[1]*vector[1]+vector[2]*vector[2]);
            if (Double.isFinite(norm) && norm <= 2*Math.PI)
                magnitude = 5 * (int)Math.round(Math.toDegrees(norm) / 5.0);
        }
        return new Sample(now, age, running ? packets : 0, running ? accepted : 0, status, fresh, rate, magnitude);
    }
}
