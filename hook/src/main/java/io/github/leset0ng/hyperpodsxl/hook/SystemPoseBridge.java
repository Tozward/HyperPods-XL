package io.github.leset0ng.hyperpodsxl.hook;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.Spatializer;
import android.os.SystemClock;
import android.util.Log;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Sole writer for a verified system spatializer. No PCM or native fallback here. */
public final class SystemPoseBridge implements AutoCloseable {
    private static final int MODE = 3, POSE = 6, FIXED = 1, WORLD = 2;
    private static final int MAX_AGE = 250, CHECK_MS = 480, SILENCE_MS = 1000;
    private static final byte[] ZERO = new byte[24];
    interface Port {
        int output(String address) throws Exception;
        boolean active() throws Exception;
        void get(int key, byte[] data) throws Exception;
        void set(int key, byte[] data) throws Exception;
    }
    interface Factory { Port create() throws Exception; }

    private final ScheduledThreadPoolExecutor worker;
    private final Factory factory;
    private final LongSupplier clock;
    private final Consumer<String> log;
    // Producer state. Never hold the monitor across a service call.
    private boolean closed, queued, paused;
    private static final long RESUME_MAX_MS = 60;
    private long resumeAt, held;
    private int retries;
    private static final class StillFixed extends IllegalStateException {}
    private String address;
    private volatile long generation;
    private float x, y, z;
    private long captured, delivered;
    // Single consumer state.
    private final ByteBuffer rotation = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
    private Port port;
    private int output;
    private String owner;
    private boolean watchdog;
    private long checkAt, retryAt, lastWrite, writes, checks, failures, lastWarning;
    private long replaced, peakAge;

    public SystemPoseBridge(Spatializer system, AudioManager audio) {
        this(() -> new AndroidPort(system, audio), SystemClock::elapsedRealtime,
            message -> Log.w("XL-Route22", message),
            new ScheduledThreadPoolExecutor(1, r -> new Thread(r, "XL-SystemPose")));
    }
    SystemPoseBridge(Factory factory, LongSupplier clock, Consumer<String> log,
                     ScheduledThreadPoolExecutor worker) {
        this.factory = factory;
        this.clock = clock;
        this.log = log;
        this.worker = worker;
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    public synchronized void route(String target, boolean active) {
        if (closed) return;
        String next = active && target != null && !target.isEmpty() ? target : null;
        if (address == null ? next == null : address.equalsIgnoreCase(next)) return;
        reset();
        address = next;
    }
    public synchronized void send(float a, float b, float c, long at) {
        if (closed || address == null || at <= captured || !(a*a+b*b+c*c <= 10f)
                || !fresh(at)) return;
        x=a; y=b; z=c; captured=at;
        if (paused) { held++; return; }
        enqueue();
    }
    // Called only on playback events. Don't prime the transport or hold audio focus.
    synchronized void playback(boolean active) {
        if (closed || paused == !active) return;
        paused = !active;
        delivered = 0;
        if (paused) {
            // Invalidate a drain already queued before the pause. Let the existing
            // watchdog return a long-idle renderer to fixed without mode thrashing.
            generation++;
            queued = false;
            resumeAt = captured = held = 0;
            if (address != null) log.accept("media idle");
            return;
        }
        if (address == null) return;
        retries=0;
        resumeAt = clock.getAsLong();
        boolean ready = captured > 0 && resumeAt >= captured && resumeAt-captured <= RESUME_MAX_MS;
        log.accept("media resume held="+held+" fresh="+ready);
        held = 0;
        if (ready) enqueue();
    }
    private void enqueue() {
        if (queued) return;
        queued = true;
        long epoch = generation;
        worker.execute(() -> drain(epoch));
    }
    private boolean fresh(long at) {
        long now = clock.getAsLong();
        return at > 0 && at <= now && now-at <= MAX_AGE;
    }
    public synchronized boolean tracking() { return fresh(delivered); }

    // START tears down the previous client even on the same playing route.
    // Only the new client gets a fresh, bounded first-write window.
    synchronized void startSession() {
        if (closed || paused || address==null) return;
        resumeAt=clock.getAsLong();
        retries=0;
    }

    public synchronized void reset() {
        if (closed) return;
        generation++;
        delivered = captured = held = resumeAt = 0;
        queued = false;
        // Fence the previous owner before accepting any work for the next route.
        if (worker.getPoolSize() > 0) worker.execute(() -> {
            release();
            retryAt = 0;
        });
    }
    @Override public synchronized void close() {
        if (closed) return;
        reset();
        closed = true;
        address = null;
        // Do not cancel a pending release when a platform drops delayed tasks on shutdown.
        if (worker.getPoolSize()==0) worker.shutdown();
        else worker.execute(worker::shutdown);
    }

    private void drain(long epoch) {
        float a,b,c;
        long at;
        String target;
        boolean resuming;
        synchronized (this) {
            if (generation != epoch || paused) return;
            queued=false;
            resuming = resumeAt != 0;
            if (resuming && clock.getAsLong()-captured > RESUME_MAX_MS) return;
            at=captured;
            if (at <= delivered) return;
            target=address;
        }
        long now=clock.getAsLong();
        if (now < retryAt || !fresh(at)) return;
        try {
            if (port == null) port=factory.create();
            int current=port.output(target);
            if (current <= 0 || (output != 0 && current != output))
                throw new IllegalStateException("route");
            // The effect may revert to FIXED even if a short pause kept the same output.
            boolean checking = resuming || output == 0 || now >= checkAt;
            if (checking && !port.active()) throw new IllegalStateException("inactive");
            if (output == 0) {
                output=current;
                if (mode(target) != FIXED) throw new IllegalStateException("busy");
                if (generation != epoch) { output=0; return; }
                owner=target;
                enable(epoch);
            } else if (checking) {
                int value=mode(target);
                if (value == FIXED) enable(epoch);
                else if (value != WORLD) throw new IllegalStateException("unknown mode");
            }
            if (checking) {
                checks++;
                checkAt=now+CHECK_MS;
            }
            // Route and mode calls can block for several producer periods.
            // The already queued drain will skip this sample once delivered.
            synchronized (this) {
                if (epoch == generation && at != captured) replaced++;
                at=captured;
                a=x; b=y; c=z;
            }
            if (!canWrite(epoch,at)) {
                release();
                return;
            }
            byte[] pose=rotation.putFloat(12,a).putFloat(16,-b).putFloat(20,-c).array();
            port.set(POSE,pose);
            writes++;
            lastWrite=clock.getAsLong();
            peakAge=Math.max(peakAge,lastWrite-at);
            synchronized (this) {
                if (epoch == generation) {
                    delivered=at;
                    if (resumeAt != 0) {
                        log.accept("resume writeMs="+(lastWrite-resumeAt)+" sampleAgeMs="+(lastWrite-at));
                        resumeAt=0;
                    }
                }
                if (!closed && !watchdog) {
                    watchdog=true;
                    worker.schedule(this::expire,SILENCE_MS,TimeUnit.MILLISECONDS);
                }
            }
            if (writes==1 || (checking && checks%10==0))
                log.accept("modeConfirmed output="+output+" writes="+writes+" checked="+checks+" failures="+failures
                    +" replaced="+replaced+" peakAgeMs="+peakAge);
        } catch (Exception | LinkageError error) {
            // Only a valid readback of FIXED on the verified owner may take this path.
            // Every retry waits for a new producer frame and rechecks route, ABI and mode.
            int retry=0;
            synchronized (this) {
                if (error instanceof StillFixed && !paused && epoch==generation
                        && resumeAt!=0 && clock.getAsLong()-resumeAt<=500 && retries<2)
                    retry=++retries;
            }
            if (retry!=0) {
                log.accept("resume still fixed retry="+retry);
                release();
                retryAt=clock.getAsLong()+(retry==1?20:60);
                return;
            }
            if (generation!=epoch) {
                release();
                return;
            }
            failures++;
            if (lastWarning==0 || now-lastWarning>=5000) {
                log.accept("pose unavailable "+error.getClass().getSimpleName()+" failures="+failures);
                lastWarning=now;
            }
            release();
            retryAt=clock.getAsLong()+CHECK_MS;
        }
    }
    private synchronized boolean canWrite(long epoch,long at) {
        return !paused && generation == epoch && fresh(at)
            && (resumeAt == 0 || clock.getAsLong()-at <= RESUME_MAX_MS);
    }
    private void expire() {
        synchronized (this) {
            long left=SILENCE_MS-(clock.getAsLong()-lastWrite);
            if (!closed && owner != null && left>0) {
                worker.schedule(this::expire,left,TimeUnit.MILLISECONDS);
                return;
            }
            watchdog=false;
        }
        release();
    }
    private void requireOutput(String target) throws Exception {
        if (output<=0 || port.output(target)!=output) throw new IllegalStateException("changed");
    }
    private int mode(String target) throws Exception {
        requireOutput(target);
        byte[] data=new byte[2];
        port.get(MODE,data);
        requireOutput(target);
        if (data[0]!=1) throw new IllegalStateException("format");
        return data[1];
    }
    private void enable(long epoch) throws Exception {
        requireOutput(owner);
        if (generation!=epoch) throw new IllegalStateException("cancel");
        port.set(MODE,new byte[]{WORLD});
        int state=mode(owner);
        if (state==FIXED) throw new StillFixed();
        if (state!=WORLD) throw new IllegalStateException("rejected");
    }
    private void release() {
        synchronized (this) { delivered=0; }
        if (owner!=null) {
            boolean zero=false, fixed=false;
            try {
                int value=mode(owner);
                if (value==WORLD || value==FIXED) {
                    try { requireOutput(owner); port.set(POSE,ZERO); zero=true; }
                    catch (Exception | LinkageError ignored) { }
                    if (value!=FIXED) {
                        requireOutput(owner);
                        port.set(MODE,new byte[]{FIXED});
                    }
                    fixed=mode(owner)==FIXED;
                }
            } catch (Exception | LinkageError ignored) { }
            log.accept("reset="+(zero && fixed)+" output="+output+" writes="+writes+" checked="+checks);
        }
        owner=null;
        port=null;
        output=0;
        writes=checks=checkAt=replaced=peakAge=0;
    }

    /** Use the calling process's existing AudioService permissions. */
    private static final class AndroidPort implements Port {
        private final Spatializer system;
        private final AudioManager audio;
        private final AudioAttributes media = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).build();
        private final Object service;
        private final Method output, read, write;
        AndroidPort(Spatializer system, AudioManager audio) throws ReflectiveOperationException {
            this.system=system;
            this.audio=audio;
            Class<?> api=Class.forName("android.media.IAudioService");
            Object binder=Class.forName("android.os.ServiceManager")
                .getMethod("getService",String.class).invoke(null,"audio");
            service=Class.forName("android.media.IAudioService$Stub")
                .getMethod("asInterface",Class.forName("android.os.IBinder")).invoke(null,binder);
            output=api.getMethod("getSpatializerOutput");
            read=api.getMethod("getSpatializerParameter",int.class,byte[].class);
            write=api.getMethod("setSpatializerParameter",int.class,byte[].class);
        }
        public boolean active() { return system.isEnabled() && system.isAvailable(); }
        public int output(String address) throws Exception {
            List<AudioDeviceInfo> devices=audio.getAudioDevicesForAttributes(media);
            if (devices.size()!=1 || devices.get(0).getType()!=AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    || !address.equalsIgnoreCase(devices.get(0).getAddress())) return 0;
            return (int)output.invoke(service);
        }
        public void get(int key,byte[] data) throws Exception { read.invoke(service,key,data); }
        public void set(int key,byte[] data) throws Exception { write.invoke(service,key,data); }
    }
}
