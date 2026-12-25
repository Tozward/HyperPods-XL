package io.github.leset0ng.hyperpodsxl.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import io.github.leset0ng.hyperpodsxl.protocol.Aacp;
import io.github.leset0ng.hyperpodsxl.protocol.AdaptiveHeadTracker;
import io.github.leset0ng.hyperpodsxl.protocol.Event;
import io.github.leset0ng.hyperpodsxl.protocol.IoSerial;
import io.github.leset0ng.hyperpodsxl.protocol.MotionCalibration;
import io.github.leset0ng.hyperpodsxl.protocol.MotionCodec;
import io.github.leset0ng.hyperpodsxl.protocol.MotionTimeline;
import io.github.leset0ng.hyperpodsxl.protocol.Quaternion;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Host-resident Spatial Audio & Head Tracking coordinator inside {@code com.xiaomi.bluetooth}.
 * Subscribes directly to {@code 0x17} motion frames, computes calibrated head-to-stage rotation
 * vectors, pushes poses straight to {@link SpatialBridgeClient} in {@code com.android.bluetooth},
 * and persists the 3x3 calibration matrix in Device-Protected Storage.
 */
final class HostSpatialTracker {
    private static final String TAG = "HyperPods-XL";
    private static final long MOTION_WATCHDOG_MS = 1_000L;
    private static final long MOTION_STALE_MS = 2_500L;
    private static final long DIAGNOSTIC_MAX_MS = 300_000L;

    static final int STATUS_IDLE = 0;
    static final int STATUS_TRACKING = 1;
    static final int STATUS_CALIBRATING = 2;
    static final int STATUS_STOPPING = 3;

    interface HostBridge {
        String boundAddress();
        String currentModel();
        String currentFirmware();
        boolean isControlConnected();
        boolean usesNativeSocket();
        Integer controlValue(int id);
        boolean writeAacp(byte[] packet);
        void reconnectControl();
        void onSpatialStateChanged();
        void onHostMessage(int code, String arg);
    }

    private volatile SpatialMemory memoryInstance;
    private synchronized SpatialMemory memory() {
        if (memoryInstance==null) {
            memoryInstance=new SpatialMemory(this,context,handler,audio,hostStorage);
            handler.post(memoryInstance);
        }
        return memoryInstance;
    }
    private volatile boolean automaticSetup;
    private final Context context;
    private final SharedPreferences hostStorage;
    private final AudioManager audio;
    private final SpatialBridgeClient spatialClient;
    private final HostBridge bridge;
    private final HandlerThread trackerThread;
    private final Handler handler;
    private final HandlerThread poseThread;
    private final Handler poseHandler;

    private final Object motionLock = new Object();
    private final MotionDiagnostics motionDiagnostics = new MotionDiagnostics();
    private final Map<Integer, MotionCodec.SensorService> services = new ConcurrentHashMap<>();
    private final MotionTimeline timeline = new MotionTimeline();
    private boolean factoryStream;
    private int predicted;
    private final LatestPose pendingPose = new LatestPose();
    private final AtomicLong poseSequence = new AtomicLong();
    private final Runnable deliverPose = this::sendLatestPose;
    // Reusable per-packet scratch, only touched while holding motionLock.
    private final List<MotionCodec.SensorService> discoveredServices = new ArrayList<>(2);
    private final double[] poseVector = new double[3];
    private final LatestPose.Snapshot sample = new LatestPose.Snapshot();

    private volatile boolean closed;
    private volatile boolean active;
    private volatile boolean forwarding;
    private volatile boolean trackingRequested;
    private volatile boolean modeChanging;
    private volatile boolean calibrationMode;
    private volatile boolean calibrationPreparing;
    private volatile boolean collecting;
    private volatile boolean stopping;
    private volatile Thread setupWorker;

    private volatile boolean audioRoute;
    private volatile boolean spatialAvailable;
    private volatile boolean spatialCompatible;
    private volatile boolean spatialNativeActive;
    private volatile boolean vendorSpoofInstalled;
    private volatile String spatialLocalMac = "";
    private volatile int spatialMode = SpatialWire.MODE_UNKNOWN;
    private volatile int statusCode = STATUS_IDLE;

    private MotionCalibration calibration = new MotionCalibration();
    private volatile List<Double> matrix = MotionCalibration.Companion.defaultMatrix("");
    private volatile boolean customCalibrated;
    private volatile boolean autoProfile;
    private volatile int activeSide;
    private final AdaptiveHeadTracker headTracker = new AdaptiveHeadTracker();
    private volatile Quaternion latest;
    private volatile long latestAt;
    private volatile long motionStartedAt;
    private volatile long session;
    private volatile long operation;
    private final MotionResume resume = new MotionResume();
    private int requestSequence;
    private final Object subscriptionLock = new Object();
    private volatile MotionResume.Attempt subscription;
    private volatile int poses;
    private final Object motionSignal = new Object();
    private final MotionOwner motionOwner = new MotionOwner();
    private volatile long motionAckError;
    private boolean ownershipTouched;
    private Integer ownershipBefore;
    private boolean resumeTrackingAfterReadback;

    private final Runnable motionWatchdog = new Runnable() {
        @Override public void run() {
            if (closed || !active) return;
            long now = SystemClock.elapsedRealtime();
            if (latestAt > 0 && now - latestAt > MOTION_STALE_MS) {
                stopMotion("Motion stream interrupted");
                return;
            }
            if (!forwarding && motionStartedAt > 0 && now - motionStartedAt > DIAGNOSTIC_MAX_MS) {
                stopMotion("Motion session finished");
                return;
            }
            handler.postDelayed(this, MOTION_WATCHDOG_MS);
        }
    };

    HostSpatialTracker(Context context, SpatialBridgeClient spatialClient, HostBridge bridge) {
        this.context = context.getApplicationContext();
        this.hostStorage = this.context.createDeviceProtectedStorageContext()
            .getSharedPreferences("hyperpods_hub", Context.MODE_PRIVATE);
        this.audio = this.context.getSystemService(AudioManager.class);
        this.spatialClient = spatialClient;
        this.bridge = bridge;

        this.trackerThread = new HandlerThread("hyperpods-spatial-tracker");
        this.trackerThread.start();
        this.handler = new Handler(trackerThread.getLooper());

        this.poseThread = new HandlerThread("hyperpods-spatial-pose");
        this.poseThread.start();
        this.poseHandler = new Handler(poseThread.getLooper());

        if (spatialClient != null) {
            spatialClient.setListener(new SpatialBridgeClient.Listener() {
                @Override public void onSpatialHostReady() {
                    refresh();
                }

                @Override public void onSpatialHostChanged() {
                    refresh();
                }

                @Override public void onSpatialHostLost() {
                    handler.post(() -> {
                        if (forwarding || active || trackingRequested || calibrationMode) {
                            stopMotion("SpatialHost lost");
                        }
                        refreshInternal();
                    });
                }
            });
        }

        ReloadLifecycle.rejectWhile(() -> active || forwarding || calibrationMode);
        ReloadLifecycle.add(this::close);
        handler.post(this::refreshInternal);
    }

    boolean audioRoute() { return audioRoute; }
    int spatialMode() { return spatialMode; }
    boolean spatialAvailable() { return spatialAvailable; }
    boolean spatialPending() { return modeChanging || trackingRequested || stopping || calibrationMode; }
    boolean spatialCalibrated() { return customCalibrated || autoProfile; }
    boolean vendorSpoofInstalled() { return vendorSpoofInstalled; }
    String localBluetoothMac() { return spatialLocalMac; }
    int statusCode() { return statusCode; }
    boolean isTrackingActive() { return forwarding; }

    boolean motionSnapshot(Bundle response) {
        MotionDiagnostics.Sample sample;
        synchronized (motionLock) {
            if (closed) return false;
            sample = motionDiagnostics.read(SystemClock.elapsedRealtime(), active, forwarding,
                trackingRequested, calibrationMode, stopping, poseVector);
        }
        sample.write(response);
        return true;
    }
    boolean isCollecting() { return collecting; }
    boolean isCalibrationPreparing() { return calibrationPreparing; }
    private volatile int cachedCalibrationProgress;

    int calibrationProgress() {
        return cachedCalibrationProgress;
    }

    void refresh() {
        if (closed) return;
        handler.post(this::refreshInternal);
    }

    void onMotionRoute(Event event) {
        if (event == null || closed) return;
        motionOwner.observe(event, SystemClock.elapsedRealtime(),spatialLocalMac);
        memory().signal();
        if (motionOwner.blocked(spatialLocalMac)) {
            resume.clear();
            synchronized (motionSignal) { motionSignal.notifyAll(); }
        }
    }

    void onConnectionChanged(boolean connected, boolean forReadback) {
        invalidateFactory();
        motionOwner.clear();
        resume.clear();
        if (closed) return;
        handler.post(() -> {
            if (!connected) {
                memory().connection();
                cancelWarm("control disconnected");
            } else memory().link(forReadback);
            // A queued switch to fixed may have saved a service since the callback.
            resume.clear();
            if (!connected) {
                resumeTrackingAfterReadback = forReadback && (resumeTrackingAfterReadback || trackingRequested || forwarding);
                if (!forReadback) ownershipTouched = false;
                if (active || forwarding || trackingRequested || calibrationMode) {
                    stopMotion(forReadback ? "Reading settings" : "Control disconnected");
                }
                refreshInternal();
                return;
            }
            if (!forReadback) resumeTrackingAfterReadback = false;
            loadCalibration();
            refreshInternal();
        });
    }

    void onWearing(Event.Wearing event) {
        if (closed || event == null) return;
        handler.post(() -> {
            memory().wearing(event.getInEarCount()>0);
            if (event.getInEarCount() == 0) {
                if (warm!=null && !warm.worn) return;
                cancelWarm("removed");
                resume.clear();
                resumeTrackingAfterReadback = false;
                if (active || forwarding || trackingRequested || calibrationMode) {
                    stopMotion("Earbuds removed");
                }
            } else if (resumeTrackingAfterReadback && bridge.isControlConnected()) {
                resumeTrackingAfterReadback = false;
                startTracking();
            }
        });
    }

    // Until claimed we only collect a fresh pose. No SpatialHost START, renderer or
    // device preference writes. Called on the tracker looper except where noted.
    private volatile SpatialWarm warm;
    boolean hasWarm() { return warm!=null; }
    private boolean warmRoute(boolean discoveryOnly) {
        return !closed && audio!=null && audio.getMode()==AudioManager.MODE_NORMAL
            && audioRoute && spatialAvailable && spatialCompatible && bridge.isControlConnected()
            && (motionOwner.localIdle(spatialLocalMac,bridge.controlValue(6))
                || (discoveryOnly && motionOwner.sharedReady(spatialLocalMac,warm!=null)));
    }
    boolean fastPlayback() {
        return autoProfile && sharedPreparationSupported() && spatialMode==SpatialWire.MODE_FIXED;
    }
    int cachedService() {
        if (!autoProfile || !sharedPreparationSupported()) return -1;
        String address=bridge.boundAddress();
        synchronized (motionLock) {
            return SpatialWarm.service(address,factoryDevice,factoryByService);
        }
    }
    private static boolean sharedPreparationSupported() {
        return "shennong".equals(android.os.Build.DEVICE) && android.os.Build.VERSION.SDK_INT==37;
    }
    boolean beginWarm(boolean worn, boolean playerPending) {
        if (active || warm!=null || forwarding || spatialPending() || !autoProfile ||
                spatialMode!=SpatialWire.MODE_FIXED || !audioRoute || !spatialAvailable || !bridge.isControlConnected()) return false;
        boolean discoveryOnly=!motionOwner.localIdle(spatialLocalMac,bridge.controlValue(6));
        if (playerPending && !discoveryOnly) return false;
        if (discoveryOnly && (!worn || !sharedPreparationSupported())) return false;
        if ((!worn || discoveryOnly) && cachedService()>0) return false;
        if (!warmRoute(discoveryOnly) || (!playerPending && audio.isMusicActive())) return false;
        String device=bridge.boundAddress();
        if (device==null || device.isEmpty()) return false;
        resume.clear();
        automaticSetup=true;
        long op=++operation;
        warm=new SpatialWarm(device,op,SystemClock.elapsedRealtime(),worn,discoveryOnly,playerPending);
        android.util.Log.w("XL-Warm24","begin worn="+worn+" discoveryOnly="+discoveryOnly+" playerPending="+playerPending);
        launchSetupWorker(op,true);
        return true;
    }
    void warmWorn() {
        SpatialWarm w=warm;
        if (w!=null) w.wear(SystemClock.elapsedRealtime());
    }
    void checkWarm() {
        SpatialWarm w=warm;
        if (w==null) return;
        long now=SystemClock.elapsedRealtime();
        if (!warmRoute(w.discoveryOnly) || !w.valid(bridge.boundAddress(),now)) {
            cancelWarm("route change");
        } else if (motionOwner.localIdle(spatialLocalMac,bridge.controlValue(6))) {
            w.ownerReady(now);
        }
    }
    void cancelWarm(String why) {
        if (warm!=null) stopMotion(why,false);
    }
    // Setup worker only. Descriptors may be discovered before wear. Never guess a
    // service id or try to acquire ownership while preparing an idle connection.
    private int warmService() {
        int service=-1;
        synchronized (motionLock) {
            for (MotionCodec.SensorService s:services.values()) {
                if ("devmotion6".equalsIgnoreCase(s.getName()) && factoryByService!=null &&
                        factoryByService.containsKey(s.getId())) {
                    if (service!=-1) return -2;
                    service=s.getId();
                }
            }
        }
        return service;
    }

    private boolean prime(SpatialWarm w,long gen,boolean requestedBeforeWear) {
        int service=warmService();
        if (service==-2) return false;
        if (service<1 && requestedBeforeWear)
            android.util.Log.w("XL-Warm24","descriptor pending until wear");
        while (!w.worn) {
            if (!currentSetup(w.op,gen) || !w.await(false,SystemClock.elapsedRealtime())) return false;
        }
        if (!currentSetup(w.op,gen)) return false;
        // Recheck after waking. A late reply may have arrived while the worker slept.
        service=warmService();
        if (service==-1 && requestedBeforeWear) {
            synchronized (subscriptionLock) {
                if (!currentSetup(w.op,gen) || warm!=w) return false;
                android.util.Log.w("XL-Warm24","one descriptor retry on wear");
                if (!bridge.writeAacp(MotionCodec.INSTANCE.descriptorRequest(++requestSequence))) return false;
            }
            awaitDescriptor(350L,w.op,gen);
            service=warmService();
        }
        if (service<1 || service>255 || !currentSetup(w.op,gen)) return false;
        android.util.Log.w("XL-Warm24","descriptor ready");
        // Discovery alone never authorizes streaming. Only a verified ownership
        // update or an eligible playback request can wake this worker.
        while (!w.maySubscribe()) {
            if (!currentSetup(w.op,gen) || !w.awaitSubscription(SystemClock.elapsedRealtime())) return false;
        }
        if (!subscribe(service,true,w.op,gen)) return false;
        if (!awaitPose(MotionResume.FIRST_SAMPLE_MS) || !currentSetup(w.op,gen)) return false;
        return adoptWarm(w,gen);
    }

    private boolean adoptWarm(SpatialWarm w,long gen) {
        android.util.Log.w("XL-Warm24","sample ready beforePlayback="+!w.claimed);
        while (!w.claimed) {
            if (!currentSetup(w.op,gen) || !w.await(true,SystemClock.elapsedRealtime())) return false;
        }
        long end=SystemClock.elapsedRealtime()+100L;
        while (!SpatialWarm.fresh(SystemClock.elapsedRealtime(),latestAt)) {
            if (!currentSetup(w.op,gen) || SystemClock.elapsedRealtime()>=end) return false;
            pauseMotion(5L);
        }
        if (!currentSetup(w.op,gen) || !trackingRequested || !memory().stillPlaying()
                || !audio.isMusicActive() || latest==null || warm!=w) return false;
        android.util.Log.w("XL-Warm24","adopt ageMs="+(SystemClock.elapsedRealtime()-latestAt));
        return true;
    }

    String memoryDevice() { return bridge.boundAddress(); }
    boolean mayRestore(boolean worn) {
        return !closed && audio!=null && SpatialChoice.eligible(worn,bridge.isControlConnected(),
            audioRoute,spatialAvailable,audio.getMode()==AudioManager.MODE_NORMAL,
            motionOwner.blocked(spatialLocalMac),audio.isMusicActive(),spatialPending());
    }
    void selectMode(int mode) {
        if (!closed) handler.post(() -> applyMode(mode,false));
    }
    void applyMode(int mode,boolean automatic) {
        if (closed || modeChanging || stopping || calibrationMode || trackingRequested) return;
        if (mode<SpatialWire.MODE_OFF || mode>SpatialWire.MODE_HEAD_TRACKING) return;
        String addr=bridge.boundAddress();
        if (addr==null || addr.isEmpty() || spatialClient==null) return;
        resumeTrackingAfterReadback=false;
        int prior=spatialMode;
        SpatialWarm w=warm;
        if (w!=null) {
            if (automatic && mode==SpatialWire.MODE_HEAD_TRACKING && warmRoute(w.discoveryOnly)) {
                trackingRequested=true;
                if (w.claim(addr,SystemClock.elapsedRealtime())) {
                    synchronized (motionSignal) { motionSignal.notifyAll(); }
                    android.util.Log.w("XL-Warm24","claim");
                    notifyChanged();
                    return;
                }
                trackingRequested=false;
            }
            cancelWarm("explicit or expired");
        }
        if (mode==SpatialWire.MODE_HEAD_TRACKING) {
            automaticSetup=automatic;
            startTracking();
            if (!automatic && trackingRequested) memory().manual(addr,mode,prior);
            if (!trackingRequested) automaticSetup=false;
            return;
        }
        boolean canStop=mode==SpatialWire.MODE_OFF && (active || forwarding);
        if (!audioRoute && !canStop) return;
        if (mode==SpatialWire.MODE_OFF) resume.clear();
        modeChanging=true;
        notifyChanged();
        try {
            if (active || forwarding) stopMotion("Switching spatial mode",mode==SpatialWire.MODE_FIXED);
            Bundle result=spatialClient.setFixed(addr,mode==SpatialWire.MODE_FIXED);
            if (!automatic && result!=null && result.getBoolean("ok",false)) memory().manual(addr,mode,prior);
            refreshInternal();
            if (automatic && result!=null && result.getBoolean("ok",false) && spatialMode==mode) memory().applied(addr,mode);
        } finally {
            modeChanging=false;
            notifyChanged();
        }
    }

    void handleCalibrationCommand(int action, float[] submittedMatrix) {
        if (closed) return;
        handler.post(() -> {
            switch (action) {
                case HubWire.CAL_START -> beginCalibration();
                case HubWire.CAL_SAMPLE -> sampleCalibrationStep();
                case HubWire.CAL_FINISH -> {
                    if (submittedMatrix != null && submittedMatrix.length == 9) {
                        List<Double> list = new ArrayList<>(9);
                        boolean valid = true;
                        for (float f : submittedMatrix) {
                            if (!Float.isFinite(f)) { valid = false; break; }
                            list.add((double) f);
                        }
                        if (valid) {
                            matrix = list;
                            customCalibrated = true;
                            persistCalibration(list);
                            notifyChanged();
                        }
                    } else {
                        sampleCalibrationStep();
                    }
                }
                case HubWire.CAL_CANCEL -> cancelCalibration();
                case HubWire.CAL_RECENTER -> recenter();
                case HubWire.CAL_SELF_CHECK -> {
                    refreshInternal();
                    boolean ok = matrix != null && audioRoute && spatialAvailable;
                    bridge.onHostMessage(ok ? HubWire.MSG_SPATIAL_SELF_CHECK_OK : HubWire.MSG_SPATIAL_SELF_CHECK_FAILED, "");
                }
            }
        });
    }

    /**
     * Processes 0x17 motion packets inline under {@link #motionLock} so high-frequency pose frames
     * never queue behind blocking setup steps on {@link #trackerThread}.
     */
    void onRawPacket(byte[] packet) {
        if (closed || !active || packet == null || packet.length < 6 || (packet[4] & 0xff) != 0x17) return;
        MotionResume.Attempt atArrival = subscription;
        long now = SystemClock.elapsedRealtime();
        boolean post = false;
        synchronized (motionLock) {
            if (!active || subscription != atArrival) return;
            motionDiagnostics.packet();
            // One protobuf pass yields both descriptors and the pose.
            Event.Motion motion = MotionCodec.INSTANCE.inspect(packet,
                atArrival == null ? -1 : atArrival.service, discoveredServices,
                atArrival == null ? null : timeline, now);
            if (!discoveredServices.isEmpty()) {
                for (int i = 0; i < discoveredServices.size(); i++) {
                    MotionCodec.SensorService s = discoveredServices.get(i);
                    if (autoProfile || factoryByService != null) {
                        cacheFactory(s.getId(), "devmotion6".equalsIgnoreCase(s.getName())
                            ? factoryDescriptor(packet, s.getId()) : null);
                    }
                    services.put(s.getId(), s);
                }
                discoveredServices.clear();
                // Descriptor-only frames never reach the pose notification below.
                synchronized (motionSignal) { motionSignal.notifyAll(); }
            }
            if (motion == null && atArrival != null && poses == 0) {
                Event.MotionAcknowledgement ack = MotionCodec.INSTANCE.acknowledgement(packet);
                if (ack != null && ack.getService() == atArrival.service && ack.getError() != 0L) {
                    motionAckError = ack.getError();
                    synchronized (motionSignal) { motionSignal.notifyAll(); }
                }
            }
            if (motion == null || atArrival == null || !atArrival.accept(subscription, motion.getService())) return;
            if (poses == 0) {
                factoryStream = selectFactory(atArrival.service);
                if (subscriptionBasis != null) {
                    android.util.Log.w(TAG, factoryStream
                        ? "stage=axes source=devmotion6-h2h" : "stage=axes source=pro-default");
                }
            }
            latest = motion.getOrientation();
            latestAt = now;
            poses++;
            motionDiagnostics.accepted(now);
            if (collecting) calibration.sample(motion.getOrientation());

            int side = motion.getSide();
            // The stream can alternate side bits during one continuous motion.
            if (subscriptionBasis == null && !autoProfile && !customCalibrated && side != 0 && side != activeSide) {
                activeSide = side;
                matrix = MotionCalibration.Companion.defaultMatrix(bridge.currentModel(), side);
            }

            List<Double> calMatrix = subscriptionBasis != null ? subscriptionBasis : matrix;
            if (forwarding && calMatrix != null) {
                // Keep the arrival clock for Binder freshness. Only the tracker uses
                // sensor deltas. No estimate of the receiver's absolute buffer depth.
                boolean timed = factoryStream && timeline.getSynchronizedClock();
                long sampled = timed ? timeline.getSampleMs() : now;
                double budget = timed && !timeline.getDiscontinuity() && audioRoute
                    && spatialNativeActive ? 40.0 + (now - sampled) : 0.0;
                headTracker.update(latest, calMatrix, sampled, poseVector, budget);
                if (headTracker.getPredictionMs() > 0) predicted++;
                if (factoryStream && (poses == 128 || poses % 3000 == 0))
                    android.util.Log.w(TAG, "stage=clock reports=" + poses + " predicted=" + predicted
                        + " " + timeline.summary());
                motionDiagnostics.vectorReady();
                post = pendingPose.publish(now, session, poseVector);
            }
        }
        if (post && !poseHandler.post(deliverPose)) pendingPose.rejected();
        synchronized (motionSignal) { motionSignal.notifyAll(); }
    }

    private void sendLatestPose() {
        if (!pendingPose.take(sample) || closed || !forwarding) return;
        final long generation = sample.generation;
        if (generation != session) return;
        if (SystemClock.elapsedRealtime() - sample.captured > 250L) return;
        String addr = bridge.boundAddress();
        if (addr.isEmpty() || spatialClient == null) return;
        if ("shennong".equals(android.os.Build.DEVICE)) protectDolbyPole(sample.vector);
        boolean accepted = spatialClient.sendPose(
            addr,
            sample.captured,
            poseSequence.incrementAndGet(),
            sample.vector
        );
        // A stale sample rejected after a slow round trip is not loss of the owner.
        // A sustained failure still trips the host's independent pose watchdog.
        if (!accepted && forwarding && generation == session
                && SystemClock.elapsedRealtime() - sample.captured <= 250L) {
            handler.post(() -> {
                if (forwarding && generation == session) {
                    stopMotion("Tracking interrupted");
                }
            });
        }
    }

    // Both Xiaomi Dolby paths reconstruct q and call asinf(2*(w*x-y*z))
    // without clamping. At a pole |w|=|x| and |y|=|z|. Nudge the angle
    // off the singularity, preserving the axis and never changing the tracker.
    static void protectDolbyPole(float[] v) {
        double x=v[0], y=v[1], z=v[2];
        double n2=x*x+y*y+z*z;
        if (n2 < 2.44 || Math.abs(Math.abs(y)-Math.abs(z)) > .006) return;
        double angle=Math.sqrt(n2);
        // w = cos(angle/2), |qx| = |x| * sin(angle/2) / angle.
        double pole=2*Math.atan2(angle, Math.abs(x));
        double margin=.0035;
        if (Math.abs(angle-pole) >= margin) return;
        if (x*y*z < 0 && Math.abs(x) > .006) return;
        double safe = angle > pole && pole+margin <= Math.PI ? pole+margin : pole-margin;
        double scale=safe/angle;
        for (int i=0;i<3;i++) v[i]=(float)(v[i]*scale);
    }

    // Internal state machine (runs on handler, with blocking motion setup offloaded to setupWorker)

    private void refreshInternal() {
        String addr = bridge.boundAddress();
        if (addr.isEmpty() || spatialClient == null) {
            audioRoute = false;
            spatialAvailable = false;
            spatialMode = SpatialWire.MODE_UNKNOWN;
            notifyChanged();
            return;
        }
        loadCalibration();
        Bundle b = spatialClient.query(addr);
        boolean ok = b.getBoolean("ok", false);
        boolean wasRouted = audioRoute;
        audioRoute = b.getBoolean("route", false);
        if (ok && wasRouted && !audioRoute && sharedPreparationSupported()) memory().routeLost();
        spatialAvailable = b.getBoolean("available", false);
        spatialCompatible = b.getBoolean("compatible", false);
        spatialNativeActive = b.getBoolean("nativeActive", false);
        if (ok) {
            vendorSpoofInstalled = b.getBoolean("vendorSpoofInstalled", false);
            String mac = b.getString("localMac", "");
            if (mac != null && !mac.isEmpty()) spatialLocalMac = mac;
        }
        boolean enabled = b.getBoolean("enabled", false);

        if (ok && !spatialCompatible && (forwarding || (trackingRequested && !calibrationMode))) {
            stopMotion("System spatial disabled");
        } else if (forwarding && !spatialNativeActive) {
            stopMotion("Spatial tracking stopped");
        }

        if (!ok) {
            spatialMode = SpatialWire.MODE_UNKNOWN;
        } else if (forwarding && spatialNativeActive) {
            spatialMode = SpatialWire.MODE_HEAD_TRACKING;
        } else if (spatialCompatible && enabled) {
            spatialMode = SpatialWire.MODE_FIXED;
        } else {
            spatialMode = SpatialWire.MODE_OFF;
        }
        notifyChanged();
    }

    private void startTracking() {
        if (forwarding || trackingRequested || stopping || modeChanging || calibrationMode) return;
        loadCalibration();
        if (matrix == null || !bridge.isControlConnected()) return;
        refreshInternal();
        if (!spatialAvailable || !audioRoute) return;

        trackingRequested = true;
        long opGen = ++operation;
        notifyChanged();

        launchSetupWorker(opGen, true);
    }

    private void beginCalibration() {
        cancelWarm("calibration");
        resumeTrackingAfterReadback = false;
        if (stopping || trackingRequested || forwarding || modeChanging || calibrationMode) return;
        if (!bridge.isControlConnected()) return;
        refreshInternal();
        synchronized (motionLock) {
            calibration = new MotionCalibration();
        }
        calibrationMode = true;
        calibrationPreparing = true;
        collecting = false;
        statusCode = STATUS_CALIBRATING;
        long opGen = ++operation;
        notifyChanged();

        launchSetupWorker(opGen, false);
    }

    private void launchSetupWorker(long opGen, boolean startForwarding) {
        interruptSetupWorker();
        Thread worker = new Thread(() -> runSetupWorkflow(opGen, startForwarding),
            "hyperpods-spatial-setup-" + opGen);
        worker.setDaemon(true);
        setupWorker = worker;
        worker.start();
    }

    private boolean canForward(long opGen,String address) {
        return !closed && operation==opGen && active && trackingRequested && spatialClient!=null
                && address!=null && !address.isEmpty() && address.equals(bridge.boundAddress())
                && bridge.isControlConnected() && audioRoute && setupAllowed(opGen)
                && (!automaticSetup || (audio!=null && audio.getMode()==AudioManager.MODE_NORMAL
                    && audio.isMusicActive()))
                && !motionOwner.blocked(spatialLocalMac);
    }

    private void runSetupWorkflow(long opGen, boolean startForwarding) {
        boolean ready = prepareMotion(opGen);
        if (closed || operation != opGen) return;
        if (!ready) {
            handler.post(() -> {
                if (operation == opGen) {
                    stopMotion(startForwarding ? "Motion unavailable" : "Calibration prepare failed");
                }
            });
            return;
        }
        if (!startForwarding) {
            handler.post(() -> {
                if (operation != opGen || !active || !calibrationMode) return;
                calibrationPreparing = false;
                scheduleWatchdog();
                notifyChanged();
            });
            return;
        }

        String addr = bridge.boundAddress();
        // START already checks that fixed rendering is enabled. Re-selecting the
        // current fixed mode resets the live renderer and its pose queue.
        boolean prepared=automaticSetup && spatialMode==SpatialWire.MODE_FIXED && sharedPreparationSupported();
        if (!canForward(opGen,addr) || (!prepared &&
                (!spatialClient.setFixed(addr,true).getBoolean("ok",false) || !canForward(opGen,addr)))) {
            handler.post(() -> {
                if (operation == opGen) stopMotion("Spatial enable failed");
            });
            return;
        }

        Bundle start = spatialClient.startTracking(addr);
        if (!start.getBoolean("ok",false) || !canForward(opGen,addr)) {
            handler.post(() -> {
                if (operation == opGen) stopMotion("Tracking start failed");
            });
            return;
        }

        handler.post(() -> {
            if (closed || operation != opGen || !active || !trackingRequested) return;
            if (!canForward(opGen,addr)) {
                stopMotion("Motion unavailable");
                return;
            }
            boolean post=false;
            synchronized (motionLock) {
                boolean fresh=latest!=null && SpatialWarm.fresh(SystemClock.elapsedRealtime(),latestAt);
                headTracker.reset(fresh ? latest : null);
                warm=null;
                forwarding=true;
                // At the reference sample the relative rotation is exactly zero.
                // A newer pose may replace it before dispatch, without an extra queue.
                if (prepared && fresh) {
                    java.util.Arrays.fill(poseVector,0.0);
                    post=pendingPose.publish(latestAt,session,poseVector);
                }
            }
            if (post && !poseHandler.post(deliverPose)) pendingPose.rejected();
            trackingRequested = false;
            statusCode = STATUS_TRACKING;
            scheduleWatchdog();
            refreshInternal();
        });
    }

    private void sampleCalibrationStep() {
        if (!calibrationMode || calibrationPreparing || forwarding) return;
        Quaternion sample;
        boolean shouldNotify = false;
        boolean finishedCalibration = false;
        synchronized (motionLock) {
            sample = latest;
            if (!active || sample == null || SystemClock.elapsedRealtime() - latestAt > 250L) return;
            if (!collecting) {
                calibration.begin(sample);
                collecting = true;
                cachedCalibrationProgress = customCalibrated && !calibrationMode ? 3 : calibration.getProgress();
                shouldNotify = true;
            } else if (!calibration.finish()) {
                collecting = false;
                cachedCalibrationProgress = customCalibrated && !calibrationMode ? 3 : calibration.getProgress();
                shouldNotify = true;
            } else {
                collecting = false;
                List<Double> replacement = calibration.matrix();
                if (replacement != null) {
                    matrix = replacement;
                    customCalibrated = true;
                    persistCalibration(replacement);
                    cachedCalibrationProgress = 3;
                    finishedCalibration = true;
                } else if (calibration.getProgress() >= 3) {
                    calibration = new MotionCalibration();
                    cachedCalibrationProgress = calibration.getProgress();
                    shouldNotify = true;
                } else {
                    cachedCalibrationProgress = calibration.getProgress();
                    shouldNotify = true;
                }
            }
        }
        if (shouldNotify) {
            notifyChanged();
            return;
        }
        if (finishedCalibration) {
            stopMotion("Calibration saved");
            bridge.onHostMessage(HubWire.MSG_SPATIAL_CALIBRATED, "");
        }
    }

    private void cancelCalibration() {
        if (!calibrationMode) return;
        stopMotion("Calibration cancelled");
        synchronized (motionLock) {
            calibration = new MotionCalibration();
        }
        loadCalibration();
        notifyChanged();
    }

    private void recenter() {
        synchronized (motionLock) {
            if (!forwarding || latest == null || SystemClock.elapsedRealtime() - latestAt > 250L) return;
            pendingPose.clear();
            headTracker.recenter(latest);
        }
        bridge.onHostMessage(HubWire.MSG_SPATIAL_RECENTERED, "");
    }

    boolean automaticRouteReady() {
        if (!sharedPreparationSupported() || !autoProfile) return true;
        return motionOwner.mayStream(spatialLocalMac,bridge.controlValue(6),
                audio!=null && audio.isMusicActive(),SystemClock.elapsedRealtime());
    }

    private boolean setupAllowed(long opGen) {
        SpatialWarm w=warm;
        if (w==null) return !automaticSetup || (memory().stillPlaying() && automaticRouteReady());
        return w.op==opGen && w.valid(bridge.boundAddress(),SystemClock.elapsedRealtime())
                && warmRoute(w.discoveryOnly) && (!w.claimed || (memory().stillPlaying() && automaticRouteReady()));
    }

    private boolean currentSetup(long opGen, long gen) {
        return !closed && active && session == gen && operation == opGen
            && setupAllowed(opGen)
            && !Thread.currentThread().isInterrupted() && !motionOwner.blocked(spatialLocalMac);
    }

    private void awaitDescriptor(long timeoutMs, long opGen, long gen) {
        awaitDescriptor(timeoutMs, opGen, gen, null);
    }

    private void awaitDescriptor(long timeoutMs, long opGen, long gen, SpatialWarm idle) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        synchronized (motionSignal) {
            while (currentSetup(opGen, gen) && (idle == null || !idle.claimed)) {
                for (MotionCodec.SensorService service : services.values()) {
                    if ("devmotion6".equalsIgnoreCase(service.getName())) return;
                }
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0L) return;
                try { motionSignal.wait(remaining); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            }
        }
    }

    // Serialize writes with cancellation. Never hold motionLock across a transport call.
    private boolean subscribe(int service, boolean quick, long opGen, long gen) {
        synchronized (subscriptionLock) {
            if (!currentSetup(opGen, gen)) return false;
            if (!bridge.writeAacp(MotionCodec.INSTANCE.subscription(service, 20000, ++requestSequence))) {
                return false;
            }
            synchronized (motionLock) {
                latest = null;
                latestAt = 0L;
                poses = 0;
                motionDiagnostics.reset();
                motionAckError = 0L;
                timeline.reset();
                predicted = 0;
                factoryStream = false;
                subscription = new MotionResume.Attempt(service, quick);
            }
            return true;
        }
    }

    private void unsubscribe(boolean switchingToFixed) {
        synchronized (subscriptionLock) {
            MotionResume.Attempt old;
            synchronized (motionLock) {
                old = subscription;
                subscription = null;
                latest = null;
                latestAt = 0L;
                poses = 0;
                motionDiagnostics.reset();
            }
            if (old == null) return;
            boolean sent = bridge.writeAacp(MotionCodec.INSTANCE.subscription(old.service, 0, ++requestSequence));
            if (switchingToFixed && forwarding && bridge.isControlConnected()) {
                resume.save(bridge.boundAddress(), old, sent, ownershipTouched);
            }
        }
    }

    // A local route, an active Android player and a recent AirPods source report must
    // agree before changing 0x06 on a shared connection. Never issue a TiPi takeover.
    private boolean tryMotionOwnership(long opGen, long gen) {
        if (automaticSetup) return false;
        if (!currentSetup(opGen, gen) || spatialClient == null || audio == null) return false;
        String addr = bridge.boundAddress();
        if (addr == null || addr.isEmpty()) return false;
        Bundle current = spatialClient.query(addr);
        if (!current.getBoolean("ok", false) || !current.getBoolean("available", false)
                || !current.getBoolean("route", false)) return false;
        String self = current.getString("localMac", "");
        synchronized (subscriptionLock) {
            if (!currentSetup(opGen, gen) || !bridge.isControlConnected() || !addr.equals(bridge.boundAddress())
                    || !self.equalsIgnoreCase(spatialLocalMac) || audio.getMode() != AudioManager.MODE_NORMAL) return false;
            Integer owns = bridge.controlValue(6);
            int permission = motionOwner.permission(self, owns, bridge.usesNativeSocket(),
                trackingRequested && !calibrationMode && audio.isMusicActive(), SystemClock.elapsedRealtime());
            if (permission == MotionOwner.DENY) {
                DiagnosticLog.i(TAG, "Motion ownership unchanged: insufficient local evidence or already owned");
                return false;
            }
            ownershipBefore = permission == MotionOwner.SINGLE ? owns : null;
            ownershipTouched = bridge.writeAacp(Aacp.INSTANCE.control(6, Collections.singletonList(1)));
            DiagnosticLog.i(TAG, ownershipTouched ? "Motion ownership: one guarded retry" : "Motion ownership write failed");
            return ownershipTouched;
        }
    }

    // Preserve packet boundaries. A pending local player can discover services
    // while ownership settles. Subscribing still requires a verified route.
    private boolean setupChannel(long op, long gen, boolean immediate, SpatialWarm idle) {
        for (byte[] packet : MotionCodec.INSTANCE.rtBuddySetup()) {
            if (!currentSetup(op, gen)) return false;
            if (!bridge.writeAacp(packet) && immediate) return false;
            if (!immediate) pauseMotion(150L, idle);
        }
        if (!immediate) pauseMotion(800L, idle);
        return currentSetup(op, gen);
    }

    private boolean requestServices(long op, long gen, long budget) {
        return requestServices(op, gen, budget, null);
    }

    private boolean requestServices(long op, long gen, long budget, SpatialWarm idle) {
        if (!currentSetup(op, gen) ||
                !bridge.writeAacp(MotionCodec.INSTANCE.descriptorRequest(++requestSequence))) return false;
        awaitDescriptor(budget, op, gen, idle);
        return currentSetup(op, gen);
    }

    private boolean prepareMotion(long opGen) {
        if (active || !bridge.isControlConnected()) return false;
        if (motionOwner.blocked(spatialLocalMac)) {
            DiagnosticLog.i(TAG, "Motion setup deferred: remote source or call");
            return false;
        }
        if (audio == null || audio.getMode() != AudioManager.MODE_NORMAL || !audioRoute) return false;

        long gen;
        synchronized (motionLock) {
            if (closed || active || operation != opGen || Thread.currentThread().isInterrupted()) return false;
            active = true;
            gen = ++session;
            headTracker.reset(null);
            latest = null;
            latestAt = 0L;
            motionStartedAt = SystemClock.elapsedRealtime();
            poses = 0;
            motionDiagnostics.reset();
            subscription = null;
            services.clear();
        }

        try {
            int previous = resume.consume(bridge.boundAddress(), trackingRequested && !calibrationMode,
                spatialMode == SpatialWire.MODE_FIXED, bridge.controlValue(6));
            // The service descriptor belongs to the control link, not to a retired
            // audio stream. Never reuse its old pose or assume it is still sending.
            SpatialWarm preparing=warm;
            if (previous < 1 && automaticSetup && autoProfile && sharedPreparationSupported()
                    && audioRoute && spatialMode==SpatialWire.MODE_FIXED
                    && (preparing!=null ? preparing.maySubscribe() && !preparing.discoveryOnly
                        : trackingRequested && memory().stillPlaying() && audio.isMusicActive())) {
                previous=cachedService();
                if (previous>0) android.util.Log.w("XL-Warm24","cached descriptor, awaiting new sample");
                else if (preparing==null) {
                    // The peer can ignore discovery until the media handoff
                    // completes. Allow one descriptor retry, never poll for it.
                    if (!setupChannel(opGen, gen, true, null) || !requestServices(opGen, gen, 350L)) return false;
                    previous = warmService();
                    if (previous == -1) {
                        if (!requestServices(opGen, gen, 350L)) return false;
                        previous = warmService();
                    }
                    android.util.Log.w("XL-Warm24","source descriptor ready="+(previous>0)
                            +" elapsedMs="+(SystemClock.elapsedRealtime()-motionStartedAt));
                }
            }
            if (previous > 0 && currentSetup(opGen, gen)) {
                boolean sent = subscribe(previous, true, opGen, gen);
                if (sent && awaitPose(MotionResume.FIRST_SAMPLE_MS) && latest != null && currentSetup(opGen, gen)) {
                    DiagnosticLog.i(TAG, "Motion resumed with fresh sample after "
                        + (SystemClock.elapsedRealtime() - motionStartedAt) + " ms");
                    return preparing==null || adoptWarm(preparing,gen);
                }
                synchronized (subscriptionLock) {
                    if (!currentSetup(opGen, gen)) return false;
                    if (sent) unsubscribe(false);
                    synchronized (motionLock) {
                        services.clear();
                        if (factoryByService!=null) factoryByService.remove(previous);
                    }
                }
            }
            if (previous>0) {
                android.util.Log.w("XL-Warm24","fresh sample unavailable, rediscover");
            }
            SpatialWarm w=warm;
            SpatialWarm interruptible = w!=null && fastPlayback() ? w : null;
            boolean pending=interruptible!=null && w.playerPending;
            if (!setupChannel(opGen, gen, pending, interruptible)) return false;
            boolean beforeWear=w!=null && !w.worn;
            boolean claimed=interruptible!=null && w.claimed;
            long budget=beforeWear || claimed ? 350L : 1500L;
            if (!requestServices(opGen, gen, budget, claimed ? null : interruptible)) return false;
            if (interruptible!=null && w.claimed && warmService()==-1
                    && !requestServices(opGen, gen, 350L)) return false;
            if (w!=null) return prime(w,gen,beforeWear);
            // First try an ordinary subscription without changing the audio owner.
            // A second pass is permitted only after all candidates failed and a guarded claim succeeded.
            for (int pass = 0; pass < 2; pass++) {
                List<Integer> discovered = new ArrayList<>();
                for (MotionCodec.SensorService s : services.values()) {
                    if ("devmotion6".equalsIgnoreCase(s.getName())) discovered.add(s.getId());
                }
                boolean fallback = discovered.isEmpty();
                if (fallback) Collections.addAll(discovered, 15, 16, 14, 6);
                for (int candidate : discovered) {
                    if (!currentSetup(opGen, gen)) return false;
                    if (!subscribe(candidate, false, opGen, gen)) {
                        DiagnosticLog.i(TAG, "Motion subscription write failed");
                        return false;
                    }
                    long wait = fallback ? 800L : 3500L;
                    if (awaitPose(wait)) return currentSetup(opGen, gen) && latest != null;
                    synchronized (subscriptionLock) {
                        if (!currentSetup(opGen, gen)) return false;
                        DiagnosticLog.i(TAG, motionAckError == 0L ? "Motion subscription: no first pose"
                            : "Motion subscription rejected, code=" + motionAckError);
                        unsubscribe(false);
                    }
                }
                if (pass != 0 || !tryMotionOwnership(opGen, gen)) return false;
                pauseMotion(1000L);
                if (!currentSetup(opGen, gen)) return false;
                bridge.writeAacp(MotionCodec.INSTANCE.descriptorRequest(++requestSequence));
                awaitDescriptor(1200L, opGen, gen);
            }
            return false;
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Motion preparation failed", error);
            return false;
        }
    }

    /** Waits out [timeoutMs] while remaining interruptible by cancellation. */
    private void pauseMotion(long timeoutMs) {
        pauseMotion(timeoutMs, null);
    }

    private void pauseMotion(long timeoutMs, SpatialWarm idle) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        synchronized (motionSignal) {
            while (!closed && active && (idle == null || !idle.claimed)) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0L) return;
                try { motionSignal.wait(remaining); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); return; }
            }
        }
    }

    /**
     * Waits until a pose arrives, the setup is cancelled, or [timeoutMs] elapses.
     * Returns true when a pose is now available.
     */
    private boolean awaitPose(long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        synchronized (motionSignal) {
            while (!closed && active && poses == 0 && motionAckError == 0L
                    && !motionOwner.blocked(spatialLocalMac)) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0L) break;
                try { motionSignal.wait(Math.min(remaining, 250L)); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); return false; }
            }
        }
        return poses > 0;
    }

    private void scheduleWatchdog() {
        handler.removeCallbacks(motionWatchdog);
        if (!closed && active) {
            handler.postDelayed(motionWatchdog, MOTION_WATCHDOG_MS);
        }
    }

    private void stopMotion(String reason) {
        stopMotion(reason, false);
    }

    private void stopMotion(String reason, boolean switchingToFixed) {
        if (stopping) return;
        resume.clear();
        stopping = true;
        SpatialWarm abandoned=warm;
        warm=null;
        if (abandoned!=null) {
            abandoned.cancel();
            android.util.Log.w("XL-Warm24","release claimed="+abandoned.claimed);
        }
        if (automaticSetup && trackingRequested && !forwarding &&
                (!audioRoute || motionOwner.blocked(spatialLocalMac) || !automaticRouteReady())) {
            memory().routeInterrupted();
        }
        automaticSetup=false;
        memory().abandon();
        operation++;
        interruptSetupWorker();
        handler.removeCallbacks(motionWatchdog);
        trackingRequested = false;
        unsubscribe(switchingToFixed);
        synchronized (motionLock) {
            active = false;
            forwarding = false;
            session++;
            calibrationMode = false;
            calibrationPreparing = false;
            collecting = false;
        }
        pendingPose.clear();

        boolean restore = ownershipTouched;
        Integer previous = ownershipBefore;
        ownershipTouched = false;
        ownershipBefore = null;
        statusCode = STATUS_STOPPING;
        notifyChanged();

        String addr = bridge.boundAddress();
        if (!addr.isEmpty() && spatialClient != null && (abandoned==null || abandoned.claimed)) {
            spatialClient.stopTracking(addr);
        }
        // Never reset a shared AACP link or undo a subsequent source switch.
        if (restore && Integer.valueOf(0).equals(previous) && bridge.isControlConnected()
                && motionOwner.single(spatialLocalMac) && audio != null && audio.getMode() == AudioManager.MODE_NORMAL
                && Integer.valueOf(1).equals(bridge.controlValue(6))) {
            bridge.writeAacp(Aacp.INSTANCE.control(6, Collections.singletonList(0)));
        }
        stopping = false;
        statusCode = STATUS_IDLE;
        if (abandoned!=null && abandoned.claimed && !forwarding && "Motion unavailable".equals(reason))
            memory().retryPlayback();
        DiagnosticLog.i(TAG, "Host spatial tracker stopped: " + reason);
        notifyChanged();
    }

    private void interruptSetupWorker() {
        Thread worker = setupWorker;
        setupWorker = null;
        if (worker != null && worker != Thread.currentThread()) {
            worker.interrupt();
        }
    }

    // All accesses hold motionLock. Independent descriptors can arrive in
    // either order. The current subscription must outlive preference refreshes.
    private Map<Integer, List<Double>> factoryByService;
    private String factoryDevice="";
    private List<Double> subscriptionBasis;

    private void invalidateFactory() {
        synchronized (motionLock) {
            factoryByService = null;
            factoryDevice = "";
            subscriptionBasis = null;
        }
    }

    private void cacheFactory(int id, List<Double> basis) {
        if (id < 1 || id > 255) return;
        if (basis == null) {
            if (factoryByService != null) factoryByService.remove(id);
            return;
        }
        String device=bridge.boundAddress();
        if (device==null || device.isEmpty()) return;
        if (factoryByService == null || !factoryDevice.equalsIgnoreCase(device)) {
            factoryByService = new HashMap<>();
            factoryDevice = device;
        }
        factoryByService.put(id, basis);
    }

    private boolean selectFactory(int id) {
        subscriptionBasis = null;
        if (!autoProfile || calibrationMode) return false;
        List<Double> basis = factoryByService == null ? null : factoryByService.get(id);
        subscriptionBasis = basis != null ? basis : factoryFallback();
        return basis != null;
    }

    // The AACP devmotion6 vector and this HIDL7 renderer need a sensor-frame
    // half-turn about X. This is a transport adaptation, not an Apple API rule.
    // For M=-R(h)diag(1,-1,-1), the tracker and DolbyHidl together deliver
    // R(h)diag(1,-1,-1) * vec(conj(q0)*qt), without Euler angles.
    private static List<Double> factoryBasis(List<Double> negativeRotation) {
        List<Double> out = new ArrayList<>(9);
        for (int i = 0; i < 9; ++i) {
            double v = negativeRotation.get(i);
            out.add(i % 3 == 0 ? v : -v);
        }
        return out;
    }

    private static List<Double> factoryFallback() {
        // Legacy Pro template in the same reference convention as the
        // observed devmotion6 descriptor. No inference from live side flags.
        return factoryBasis(MotionCalibration.Companion.defaultMatrix("Pro", 1));
    }

    private static List<Double> factoryDecode(Object value) {
        if (!(value instanceof byte[]) || ((byte[]) value).length != 8) return null;
        byte[] bytes = (byte[]) value;
        double[] q = new double[4];
        double sum = 0;
        for (int i = 0; i < 4; i++) {
            q[i] = (short)((bytes[2*i] & 255) | (bytes[2*i+1] << 8)) / 32767.0;
            sum += q[i]*q[i];
        }
        // Reject corrupt and incompatible payloads before normalization.
        if (sum < 0.98 || sum > 1.02) return null;
        Quaternion h = new Quaternion(q[0],q[1],q[2],q[3]);
        return factoryBasis(MotionCalibration.Companion.fromHeadToHeadsetQuaternion(h));
    }

    // Descriptor-only cursor. MotionCodec.inspect has already validated WX
    // framing and the optional trailer. Avoid scanning raw bytes for a magic
    // string: field 5 must contain this service ID and its own IO dictionary.
    private static int factoryInt(byte[] p, int[] cursor, int end) {
        int n = 0;
        for (int shift=0; shift<=28 && cursor[0]<end; shift+=7) {
            int b = p[cursor[0]++] & 255;
            if (shift==28 && b>7) return -1;
            n |= (b & 127) << shift;
            if (b<128) return n;
        }
        return -1;
    }

    private static List<Double> factoryDescriptor(byte[] p, int service) {
        int[] cursor = {12};
        int limit = p.length;
        int descEnd = -1, id = -1, start = -1, length = 0;
        boolean trailerAllowed = false;
        List<Double> found = null;
        while (cursor[0] < limit || descEnd >= 0) {
            int pos = cursor[0];
            if (pos == descEnd) {
                if (id == service && start >= 0) {
                    Map<?,?> meta = IoSerial.INSTANCE.dictionary(p, start, length);
                    if (found != null || meta == null || !"devmotion6".equals(meta.get("AccessoryService"))) return null;
                    found = factoryDecode(meta.get("H2HTransformation"));
                    if (found == null) return null;
                }
                descEnd = -1;
                continue;
            }
            if (descEnd < 0 && trailerAllowed && limit-pos == 2) break;
            int end = descEnd < 0 ? limit : descEnd;
            int tag = factoryInt(p,cursor,end);
            if (tag<8) return null;
            int wire = tag & 7;
            if (wire == 0) {
                if (descEnd >= 0 && tag == 8) {
                    if (id != -1) return null;
                    id = factoryInt(p,cursor,end);
                    if (id <= 0) return null;
                } else {
                    if (descEnd < 0 && tag == 16 && cursor[0] < end) trailerAllowed = (p[cursor[0]] & 4) != 0;
                    do {
                        if (cursor[0] >= end) return null;
                    } while (p[cursor[0]++] < 0);
                }
                continue;
            }
            int size = wire==2 ? factoryInt(p,cursor,end) : wire==1 ? 8 : wire==5 ? 4 : -1;
            if (size < 0 || size > end-cursor[0]) return null;
            if (descEnd < 0 && tag == 42) {
                descEnd = cursor[0]+size;
                id = start = -1;
                continue;
            }
            if (descEnd >= 0 && tag == 18) {
                if (start != -1) return null;
                start = cursor[0];
                length = size;
            }
            cursor[0] += size;
        }
        return found;
    }

    private String calibrationKey = "";

    private void loadCalibration() {
        if (calibrationMode) return;
        String addr = bridge.boundAddress();
        String model = bridge.currentModel();
        String fw = bridge.currentFirmware();
        String key = addr + "|" + model + "|" + fw + "|" + activeSide;
        if (key.equals(calibrationKey)) return;
        calibrationKey = key;
        boolean supported = "shennong".equals(android.os.Build.DEVICE) &&
            ("A3063".equals(model) || "A3064".equals(model) || "A3065".equals(model)) && !addr.isEmpty();
        autoProfile = supported;
        List<Double> fallback = supported ? factoryFallback() : MotionCalibration.Companion.defaultMatrix(model, activeSide);
        if (addr.isEmpty() || model.isEmpty() || fw.isEmpty()) {
            customCalibrated = false;
            matrix = fallback;
            return;
        }
        if (!addr.equalsIgnoreCase(hostStorage.getString("spatial_cal_addr", ""))
            || !model.equals(hostStorage.getString("spatial_cal_model", ""))
            || !fw.equals(hostStorage.getString("spatial_cal_firmware", ""))) {
            customCalibrated = false;
            matrix = fallback;
            return;
        }
        // Retain legacy values for rollback, but opt into manual mode only
        // after an explicit successful calibration with this coordinate chain.
        String raw = hostStorage.getString("spatial_cal_matrix", null);
        if (supported && !"h2h-v1".equals(hostStorage.getString("spatial_cal_basis", ""))) {
            customCalibrated = false;
            matrix = fallback;
            return;
        }
        if (raw == null || raw.isEmpty()) {
            customCalibrated = false;
            matrix = fallback;
            return;
        }
        String[] parts = raw.split(",");
        if (parts.length != 9) {
            customCalibrated = false;
            matrix = fallback;
            return;
        }
        List<Double> parsed = new ArrayList<>(9);
        for (String part : parts) {
            try {
                double val = Double.parseDouble(part.trim());
                if (!Double.isFinite(val)) { customCalibrated = false; matrix = fallback; return; }
                parsed.add(val);
            } catch (NumberFormatException ignored) {
                customCalibrated = false;
                matrix = fallback;
                return;
            }
        }
        autoProfile = false;
        customCalibrated = true;
        matrix = parsed;
    }

    private void persistCalibration(List<Double> values) {
        autoProfile = false;
        calibrationKey = "";
        String addr = bridge.boundAddress();
        String model = bridge.currentModel();
        String fw = bridge.currentFirmware();
        if (addr.isEmpty() || values == null || values.size() != 9) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 9; i++) {
            if (i > 0) sb.append(',');
            sb.append(values.get(i));
        }
        hostStorage.edit()
            .putString("spatial_cal_addr", addr)
            .putString("spatial_cal_model", model)
            .putString("spatial_cal_firmware", fw)
            .putString("spatial_cal_matrix", sb.toString())
            .putString("spatial_cal_basis", "h2h-v1")
            .apply();
    }

    private void notifyChanged() {
        memory().changed();
        bridge.onSpatialStateChanged();
    }

    private void close() {
        SpatialWarm w=warm;
        if (w!=null) w.cancel();
        if (memoryInstance!=null) memoryInstance.close();
        closeTracker();
    }
    private void closeTracker() {
        closed = true;
        operation++;
        interruptSetupWorker();
        pendingPose.clear();
        handler.removeCallbacksAndMessages(null);
        poseHandler.removeCallbacksAndMessages(null);
        if (active || forwarding) {
            String addr = bridge.boundAddress();
            if (!addr.isEmpty() && spatialClient != null) {
                CountDownLatch done = new CountDownLatch(1);
                if (poseHandler.post(() -> {
                    try {
                        spatialClient.stopTrackingOnShutdown(addr);
                    } finally {
                        done.countDown();
                    }
                })) {
                    try { done.await(500L, TimeUnit.MILLISECONDS); }
                    catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
            }
        }
        active = false;
        forwarding = false;
        calibrationMode = false;
        calibrationPreparing = false;
        collecting = false;
        poseThread.quitSafely();
        trackerThread.quitSafely();
    }
}
