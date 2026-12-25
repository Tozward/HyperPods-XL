package io.github.leset0ng.hyperpodsxl.hook;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import io.github.leset0ng.hyperpodsxl.protocol.AudioGateMode;
import io.github.leset0ng.hyperpodsxl.protocol.Battery;
import io.github.leset0ng.hyperpodsxl.protocol.ControlCommands;
import io.github.leset0ng.hyperpodsxl.protocol.Event;
import io.github.leset0ng.hyperpodsxl.protocol.HeadsetPresence;
import io.github.leset0ng.hyperpodsxl.protocol.OnDemandRoutingPolicy;
import io.github.leset0ng.hyperpodsxl.protocol.PlaybackWakeDecision;
import io.github.leset0ng.hyperpodsxl.protocol.Proximity;
import io.github.leset0ng.hyperpodsxl.protocol.Reading;
import io.github.leset0ng.hyperpodsxl.protocol.SmartRoutingAction;
import io.github.leset0ng.hyperpodsxl.protocol.SmartRoutingBannerEffect;
import io.github.leset0ng.hyperpodsxl.protocol.SmartRoutingCodec;
import io.github.leset0ng.hyperpodsxl.protocol.SmartRoutingPolicy;
import io.github.leset0ng.hyperpodsxl.protocol.SmartRoutingSnapshot;
import io.github.leset0ng.hyperpodsxl.protocol.SmartRoutingYieldBanner;
import io.github.leset0ng.hyperpodsxl.protocol.WakeIntent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Host-resident Smart Routing coordinator inside {@code com.xiaomi.bluetooth}.
 * Owns multipoint takeover/yield decisions, stealth AACP-first wakes, standby retirement
 * when out of ear, screen-on pre-warm, and Super Island yield banners without app IPC.
 */
@SuppressLint("MissingPermission")
final class HostSmartRouting {
    private static final String TAG = "HyperPods-XL";
    private static final String ACTIVE_DEVICE_CHANGED = "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED";

    private static final long YIELD_COOLDOWN_MS = 1_200L;
    private static final long COOLDOWN_RETRY_MARGIN_MS = 50L;
    private static final long DISCONNECT_PENDING_MS = 1_500L;
    private static final long TAKEOVER_AUDIO_SOURCE_GRACE_MS = 1_500L;
    private static final long CONNECT_AFTER_HIJACK_MS = 30L;
    private static final long UNMUTE_SETTLE_MS = 60L;
    private static final long TAKEOVER_MUTE_TIMEOUT_MS = 2_500L;
    private static final long WAKE_SETTLE_MS = 180L;
    private static final long ON_DEMAND_WAKE_EXPIRE_MS = 12_500L;
    private static final long PROXIMITY_FRESH_MS = 15_000L;
    private static final long SCREEN_ON_PREWARM_WINDOW_MS = 10_000L;

    interface HostBridge {
        String boundAddress();
        boolean isControlConnected();
        boolean isReadingBack();
        boolean hasPendingControlWork();
        Boolean lidOpen();
        Map<Integer, Reading> readings();
        long lastHeardAt();
        boolean writeAacp(byte[] packet);
        void beginVolumeClaim();
        void confirmVolumeSource();
        boolean enqueueAnc(int mode);
        String spatialLocalMac();
        boolean requestWake(WakeIntent intent, boolean manual, boolean reverse);
        boolean retireStandby();
        void touchStealthActivity();
        void showYieldIsland(String peerName);
        void dismissYieldIsland();
        void onSmartRoutingStateChanged();
    }

    private record PendingWake(boolean manual, boolean reverse, long requestedAtMs) {}

    private final Context context;
    private final SharedPreferences remotePrefs;
    private final AudioManager audio;
    private final SpatialBridgeClient spatialClient;
    private final HostBridge bridge;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread ioThread;
    private final Handler ioHandler;

    private final SmartRoutingPolicy policy = new SmartRoutingPolicy();
    private volatile SmartRoutingSnapshot latestSnapshot = new SmartRoutingSnapshot();
    private final OnDemandRoutingPolicy wakePolicy;
    private final SmartRoutingYieldBanner yieldBanner = new SmartRoutingYieldBanner();

    private volatile boolean closed;
    private volatile long controlEpoch;
    private volatile long routeRevision;
    private final PeerStandby standby = new PeerStandby();
    private boolean retryClaim;
    private final ManualProfileSelection manualSelection = new ManualProfileSelection();
    private boolean audioStateKnown;
    private boolean audioReady;
    private int wearCount = -1;
    private long playBeforeWear = -1;
    private boolean lastKnownOutOfEar;
    private long screenOnPreWarmUntil;
    private long yieldCooldownUntil;
    private long takeOverGraceUntil;
    private long disconnectPendingUntil;
    private boolean mutedForTakeOver;
    private int hostAudioScore = SmartRoutingCodec.SCORE_IDLE;
    private PendingWake pendingWake;
    private Proximity latestProximity;
    private long latestProximityAt;
    private boolean lidStealthPreWarm;
    private boolean ownsSeen;
    private boolean peersSeen;
    private boolean receiverRegistered;

    private final Runnable unmuteTimeout = this::unmuteAfterTakeOver;
    private final Runnable retryPlaybackAfterCooldown = this::retryPendingPlayback;
    private final Runnable playbackDebounceRunnable = this::evaluateDebouncedPlayback;
    private final Runnable settleWakeRunnable = this::executePendingTakeOver;
    private final Runnable expireWakeRunnable = this::expirePendingWake;
    private final Runnable standbyRetireRunnable = this::maybeRetireStandby;

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (closed || !ReloadLifecycle.isActive() || intent == null) return;
            String action = intent.getAction();
            if (action == null) return;
            if (ManualProfileSelection.ACTION.equals(action)) {
                if (getSentFromUid() != android.os.Process.BLUETOOTH_UID ||
                        !BluetoothAudioWire.HOST.equals(getSentFromPackage()) || !isActive()) return;
                String address = intent.getStringExtra("address");
                if (address == null || !address.equalsIgnoreCase(bridge.boundAddress()) || audioReady) return;
                manualSelection.request(address, intent.getLongExtra("at", 0), SystemClock.elapsedRealtime());
                return;
            }
            if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
                if (device == null || !device.getAddress().equalsIgnoreCase(bridge.boundAddress())) return;
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    audioStateKnown = true;
                    audioReady = true;
                    onAudioRouteConnected();
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    audioStateKnown = true;
                    audioReady = false;
                    retryClaim = false;
                    onAudioRouteDisconnected();
                }
            } else if (ACTIVE_DEVICE_CHANGED.equals(action)) {
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
                if (device != null && device.getAddress().equalsIgnoreCase(bridge.boundAddress())) {
                    onAudioRouteActive();
                }
            } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                onScreenOff();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                onScreenOn();
            }
        }
    };

    HostSmartRouting(Context context, SharedPreferences remotePrefs, SpatialBridgeClient spatialClient,
            OnDemandRoutingPolicy wakePolicy, HostBridge bridge) {
        this.context = context.getApplicationContext();
        this.remotePrefs = remotePrefs;
        this.audio = this.context.getSystemService(AudioManager.class);
        this.spatialClient = spatialClient;
        this.wakePolicy = wakePolicy;
        this.bridge = bridge;
        this.ioThread = new HandlerThread("hyperpods-smart-routing-io");
        this.ioThread.start();
        this.ioHandler = new Handler(ioThread.getLooper());

        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(ACTIVE_DEVICE_CHANGED);
        filter.addAction(ManualProfileSelection.ACTION);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        this.context.registerReceiver(systemReceiver, filter, null, main, Context.RECEIVER_EXPORTED);
        this.receiverRegistered = true;

        ReloadLifecycle.add(this::close);
    }

    // BluetoothAdapter.getAddress/getName cross Binder and the adapter's service on every
    // call; these values change only with the adapter state, so cache them briefly.
    private static final long DEVICE_IDENTITY_TTL_MS = 30_000L;
    private volatile String cachedLocalMac = "";
    private volatile long cachedLocalMacAt;
    private volatile String cachedDeviceName = "";
    private volatile long cachedDeviceNameAt;

    String localBluetoothMac() {
        long now = SystemClock.elapsedRealtime();
        if (!cachedLocalMac.isEmpty() && now - cachedLocalMacAt < DEVICE_IDENTITY_TTL_MS) return cachedLocalMac;
        String resolved = "";
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter != null) {
            try {
                String mac = adapter.getAddress();
                if (SmartRoutingCodec.INSTANCE.isValidMac(mac == null ? "" : mac)) resolved = mac;
            } catch (RuntimeException ignored) {}
        }
        if (resolved.isEmpty()) {
            String fallback = bridge.spatialLocalMac();
            if (SmartRoutingCodec.INSTANCE.isValidMac(fallback == null ? "" : fallback)) resolved = fallback;
        }
        if (!resolved.isEmpty()) {
            cachedLocalMac = resolved;
            cachedLocalMacAt = now;
        }
        return resolved;
    }

    private String localDeviceName() {
        long now = SystemClock.elapsedRealtime();
        if (!cachedDeviceName.isEmpty() && now - cachedDeviceNameAt < DEVICE_IDENTITY_TTL_MS) return cachedDeviceName;
        String resolved = "";
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter != null) {
            try {
                String name = adapter.getName();
                if (name != null && !name.trim().isEmpty()) resolved = name.trim();
            } catch (RuntimeException ignored) {}
        }
        if (resolved.isEmpty()) {
            String model = Build.MODEL;
            resolved = (model != null && !model.trim().isEmpty()) ? model.trim() : "Android";
        }
        cachedDeviceName = resolved;
        cachedDeviceNameAt = now;
        return resolved;
    }

    private void publishSnapshot() {
        latestSnapshot = policy.snapshot(localBluetoothMac());
    }

    boolean isYieldedToPeer() {
        return latestSnapshot.getYieldedToPeer();
    }

    boolean isStandby() {
        SmartRoutingSnapshot snap = latestSnapshot;
        return snap.getYieldedToPeer() || snap.getAudioSourceIsRemote();
    }

    void onStealthActivity() {
        onMain(this::scheduleStandbyRetirementCheck);
    }

    int statusCode() {
        SmartRoutingSnapshot snap = latestSnapshot;
        if (snap.getYieldedToPeer()) return 2;
        if (snap.getOwnsConnection() != null && snap.getOwnsConnection()) return 1;
        return 0;
    }

    boolean isStealthAwake() {
        return !bridge.boundAddress().isEmpty() && isSmartRoutingEnabled();
    }

    void onConnectionChanged(boolean connected, boolean forReadback) {
        onMain(() -> {
            if (!connected) {
                if (forReadback) return;
                controlEpoch++;
                standby.reset();
                retryClaim = false;
                main.removeCallbacks(playbackDebounceRunnable);
                lidStealthPreWarm = false;
                unmuteAfterTakeOver();
                main.removeCallbacks(retryPlaybackAfterCooldown);
                main.removeCallbacks(standbyRetireRunnable);
                main.removeCallbacks(settleWakeRunnable);
                manualSelection.source("", false);
                policy.reset();
                publishSnapshot();
                ownsSeen = false;
                peersSeen = false;
                lastKnownOutOfEar = (wearCount == 0);
                wearCount = -1;
                playBeforeWear = -1;
                applyBanner(yieldBanner.onReclaimedOrDisconnected());
                yieldCooldownUntil = 0L;
                takeOverGraceUntil = 0L;
                disconnectPendingUntil = 0L;
                bridge.onSmartRoutingStateChanged();
                return;
            }
            if (!forReadback) {
                controlEpoch++;
                standby.reset();
                retryClaim = false;
                ownsSeen = false;
                peersSeen = false;
                boolean streaming = hostAudioScore >= SmartRoutingCodec.SCORE_HIJACK_MIN;
                policy.onLocalAudioScoreChanged(
                    localBluetoothMac(),
                    hostAudioScore,
                    streaming,
                    localDeviceName(),
                    streaming ? "android.media" : "NA"
                );
            }
            lastKnownOutOfEar = false;
            screenOnPreWarmUntil = 0L;
            if (pendingWake != null) {
                main.removeCallbacks(settleWakeRunnable);
                main.postDelayed(settleWakeRunnable, WAKE_SETTLE_MS);
            }
            scheduleStandbyRetirementCheck();
        });
    }

    void onPageFailed() {
        onMain(() -> {
            lidStealthPreWarm = false;
            clearPendingWake();
        });
    }

    void onLidClosed() {
        onMain(() -> lidStealthPreWarm = false);
    }

    void prepareDirectAudioConnect() {
        onMain(() -> {
            lidStealthPreWarm = false;
            screenOnPreWarmUntil = 0L;
            synchronized (wakePolicy) {
                wakePolicy.onReclaimedOrAudioConnected();
            }
        });
    }

    void startLidStealthPreWarm() {
        onMain(() -> {
            if (!canOperate() || bridge.isControlConnected() || isAudioConnected()) return;
            lidStealthPreWarm = true;
            screenOnPreWarmUntil = 0L;
            String addr = bridge.boundAddress();
            ioHandler.post(() -> {
                if (spatialClient != null) spatialClient.setAudioGate(addr, AudioGateMode.BLOCK_STEALTH_CONTROL);
                bridge.requestWake(WakeIntent.STEALTH_CONTROL, false, false);
            });
            scheduleStandbyRetirementCheck();
        });
    }

    void onWearing(Event.Wearing event) {
        if (event == null) return;
        onMain(() -> {
            int previous = wearCount;
            wearCount = event.getInEarCount();
            if (wearCount > 0) {
                lastKnownOutOfEar = false;
                long play = playBeforeWear;
                playBeforeWear = -1;
                if (previous == 0 && recentMediaStart(play, SystemClock.elapsedRealtime(), hostAudioScore)
                        && isActive() && isYieldedToPeer()) {
                    evaluateDebouncedPlayback();
                }
                if (lidStealthPreWarm && canOperate() && !isAudioConnected() && !isYieldedToPeer()
                        && !policy.isRemoteCallActive(localBluetoothMac())
                        && !PopupDriver.hasCompetingBluetoothOutput(context, bridge.boundAddress())) {
                    lidStealthPreWarm = false;
                    DiagnosticLog.i(TAG, "Promoting SmartRouting lid stealth pre-warm on wearing");
                    takeOver(false, false);
                    return;
                }
            } else if (previous > 0) {
                synchronized (wakePolicy) {
                    wakePolicy.touchStandbyGrace(SystemClock.elapsedRealtime());
                }
            }
            scheduleStandbyRetirementCheck();
        });
    }

    void onProximityStatus(Proximity status) {
        onMain(() -> {
            if (closed || status == null) return;
            latestProximity = status;
            latestProximityAt = SystemClock.elapsedRealtime();
            if (Boolean.TRUE.equals(bridge.lidOpen())) {
                lastKnownOutOfEar = false;
            }
            if (lidStealthPreWarm && status.getInEar() && !status.getRemoteAudioActive()
                    && canOperate() && !isAudioConnected() && !isYieldedToPeer()
                    && !PopupDriver.hasCompetingBluetoothOutput(context, bridge.boundAddress())) {
                lidStealthPreWarm = false;
                DiagnosticLog.i(TAG, "Promoting SmartRouting lid stealth pre-warm on BLE in-ear");
                takeOver(false, false);
                return;
            }
            if (screenOnPreWarmUntil > SystemClock.elapsedRealtime()) {
                maybePreWarmOnScreenOn();
            }
        });
    }

    void onProximityHeard() {
        onMain(() -> {
            if (closed) return;
            if (Boolean.TRUE.equals(bridge.lidOpen())) {
                lastKnownOutOfEar = false;
            }
            if (screenOnPreWarmUntil > SystemClock.elapsedRealtime()) {
                maybePreWarmOnScreenOn();
            }
        });
    }

    void onConnectedDevices(Event.ConnectedDevices event) {
        if (event == null) return;
        onMain(() -> {
            if (!isActive()) return;
            String selfMac = localBluetoothMac();
            List<SmartRoutingAction> actions = policy.onConnectedDevices(selfMac, event, localDeviceName());
            latestSnapshot = policy.snapshot(selfMac);
            DiagnosticLog.i(TAG, "SmartRouting peers=" + event.getDevices().size() + " actions=" + actions.size());
            peersSeen = true;
            bridge.onSmartRoutingStateChanged();
            dispatch(actions);
            updateStandby(selfMac, false);
            if (pendingWake != null && (ownsSeen || peersSeen)) {
                main.removeCallbacks(settleWakeRunnable);
                executePendingTakeOver();
            }
        });
    }

    void onControl(Event.Control event) {
        if (event == null || event.getId() != SmartRoutingCodec.OWNS_CONNECTION_ID) return;
        onMain(() -> {
            if (!isActive()) return;
            String selfMac = localBluetoothMac();
            List<SmartRoutingAction> actions = policy.onControl(event);
            SmartRoutingSnapshot snap = policy.snapshot(selfMac);
            latestSnapshot = snap;
            ownsSeen = true;
            long now = SystemClock.elapsedRealtime();
            if (Boolean.TRUE.equals(snap.getOwnsConnection())) {
                synchronized (wakePolicy) { wakePolicy.onReclaimedOrAudioConnected(); }
                applyBanner(yieldBanner.onReclaimedOrDisconnected());
            } else if (snap.getYieldedToPeer()) {
                synchronized (wakePolicy) { wakePolicy.onYielded(now); }
            }
            bridge.onSmartRoutingStateChanged();
            dispatch(actions);
            updateStandby(selfMac, false);
            if (pendingWake != null && peersSeen) {
                main.removeCallbacks(settleWakeRunnable);
                executePendingTakeOver();
            }
            scheduleStandbyRetirementCheck();
        });
    }

    void onAudioSource(Event.AudioSource event) {
        if (event == null) return;
        onMain(() -> {
            if (!isActive()) return;
            String selfMac = localBluetoothMac();
            boolean remoteEvent = event.getState() != 0 && !event.getMac().isEmpty()
                && !selfMac.isEmpty() && !event.getMac().equalsIgnoreCase(selfMac);
            if (!remoteEvent) takeOverGraceUntil = 0L;
            if (event.getState() != 0 && !selfMac.isEmpty() && selfMac.equalsIgnoreCase(event.getMac())) {
                bridge.confirmVolumeSource();
            }
            boolean suppressYield = remoteEvent && SystemClock.elapsedRealtime() < takeOverGraceUntil;
            boolean localAudio = isAudioConnected() && SystemClock.elapsedRealtime() >= disconnectPendingUntil;
            manualSelection.source(event.getMac(), remoteEvent &&
                event.getState() == SmartRoutingPolicy.AUDIO_SOURCE_MEDIA);
            if (localAudio && keepManualRoute()) suppressYield = true;
            List<SmartRoutingAction> actions = policy.onAudioSource(selfMac, event, localAudio, suppressYield);
            DiagnosticLog.i(TAG, "SmartRouting audioSource state=" + event.getState()
                + " mac=" + event.getMac() + " localAudio=" + localAudio
                + " suppressYield=" + suppressYield + " actions=" + actions.size());
            SmartRoutingSnapshot snap = policy.snapshot(selfMac);
            latestSnapshot = snap;
            if (snap.getYieldedToPeer()) {
                synchronized (wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()); }
            }
            bridge.onSmartRoutingStateChanged();
            dispatch(actions);
            updateStandby(selfMac, true);
            scheduleStandbyRetirementCheck();
        });
    }

    void onSmartRouting(Event.SmartRouting event) {
        if (event == null) return;
        onMain(() -> {
            if (!isActive()) return;
            String selfMac = localBluetoothMac();
            List<SmartRoutingAction> actions = policy.onSmartRouting(event);
            DiagnosticLog.i(TAG, "SmartRouting rx sender=" + event.getSenderMac()
                + " hijackReq=" + event.getHijackRequest()
                + " rxScore=" + event.getAudioRoutingScore()
                + " rxCat=" + event.getOtherDeviceAudioCategory()
                + " setOwnFalse=" + event.getSetOwnershipToFalse()
                + " localScore=" + hostAudioScore
                + " actions=" + actions.size());
            SmartRoutingSnapshot snap = policy.snapshot(selfMac);
            latestSnapshot = snap;
            if (snap.getYieldedToPeer()) {
                synchronized (wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()); }
            }
            bridge.onSmartRoutingStateChanged();
            Integer score = event.getAudioRoutingScore();
            if (score == null) score = event.getOtherDeviceAudioCategory();
            dispatch(actions, score == null ? 0 : score);
            updateStandby(selfMac, false);
            scheduleStandbyRetirementCheck();
        });
    }

    // Source and remote priority are independent notifications. Never treat the
    // default source (NONE) as proof that the peer actually finished playback.
    static final class PeerStandby {
        private boolean idleReported;
        private volatile boolean eligible;

        void reset() { idleReported = eligible = false; }

        boolean update(boolean sourceEvent, SmartRoutingSnapshot snap, int score) {
            boolean previous = eligible;
            if (!snap.getYieldedToPeer() || snap.getBlockedByReverse()
                    || Boolean.TRUE.equals(snap.getOwnsConnection())
                    || snap.getAudioSourceState() != SmartRoutingPolicy.AUDIO_SOURCE_NONE) {
                idleReported = false;
            } else if (sourceEvent) {
                idleReported = true;
            }
            eligible = idleReported && score <= SmartRoutingCodec.SCORE_IDLE;
            return previous != eligible;
        }

        boolean eligible() { return eligible; }
    }

    private void updateStandby(String selfMac, boolean sourceEvent) {
        if (spatialClient == null || !"shennong".equals(Build.DEVICE) || Build.VERSION.SDK_INT != 37) return;
        if (!standby.update(sourceEvent, latestSnapshot, policy.activeRemoteScore(selfMac))) return;
        long epoch = controlEpoch, revision = routeRevision;
        String addr = bridge.boundAddress();
        boolean idle = standby.eligible();
        ioHandler.post(() -> {
            if (!currentBatch(epoch, addr) || revision != routeRevision) return;
            boolean allow = idle && !PopupDriver.hasCompetingBluetoothOutput(context, addr);
            if (revision == routeRevision && currentBatch(epoch, addr) && idle == standby.eligible())
                spatialClient.peerIdle(addr, allow);
        });
    }

    void onWakeRequest(boolean takeOver, String command, int value) {
        onMain(() -> {
            if (!canOperate()) return;
            if (takeOver) {
                takeOver(true, false);
                return;
            }
            if ("anc".equals(command) && value >= 1 && value <= 4) {
                bridge.enqueueAnc(value);
                scheduleStandbyRetirementCheck();
                return;
            }
            if (bridge.isControlConnected() || bridge.isReadingBack()) {
                bridge.touchStealthActivity();
                scheduleStandbyRetirementCheck();
                return;
            }
            String addr = bridge.boundAddress();
            ioHandler.post(() -> {
                if (spatialClient != null) spatialClient.setAudioGate(addr, AudioGateMode.BLOCK_STEALTH_CONTROL);
                bridge.requestWake(WakeIntent.STEALTH_CONTROL, true, false);
            });
            scheduleStandbyRetirementCheck();
        });
    }

    void takeOver(boolean manual, boolean reverse) {
        onMain(() -> {
            if (!canOperate()) return;
            String selfMac = localBluetoothMac();
            if (!SmartRoutingCodec.INSTANCE.isValidMac(selfMac)) return;
            boolean automaticMedia = !manual && !reverse && hostAudioScore < SmartRoutingCodec.SCORE_RINGTONE;
            if (automaticMedia && PopupDriver.hasCompetingBluetoothOutput(context, bridge.boundAddress())) return;
            boolean localAudio = isAudioConnected();
            if (!bridge.isControlConnected()) {
                if (bridge.isReadingBack()) {
                    if (localAudio && !manual && !reverse) return;
                    long now = SystemClock.elapsedRealtime();
                    pendingWake = new PendingWake(manual, reverse, now);
                    main.removeCallbacks(expireWakeRunnable);
                    main.postDelayed(expireWakeRunnable, ON_DEMAND_WAKE_EXPIRE_MS);
                    return;
                }
                beginOnDemandTakeOver(manual, reverse);
                return;
            }
            if (!manual && !reverse && !isReadyForAutoTakeOver()) return;
            List<SmartRoutingAction> actions = policy.requestTakeOver(
                selfMac, manual, reverse, localAudio && !retryClaim, hostAudioScore, localDeviceName());
            latestSnapshot = policy.snapshot(selfMac);
            bridge.onSmartRoutingStateChanged();
            if (!actions.isEmpty()) {
                synchronized (wakePolicy) { wakePolicy.onReclaimedOrAudioConnected(); }
                takeOverGraceUntil = SystemClock.elapsedRealtime() + TAKEOVER_AUDIO_SOURCE_GRACE_MS;
                boolean connectsAudio = actions.stream().anyMatch(a -> a instanceof SmartRoutingAction.ConnectAudio);
                if (!localAudio && connectsAudio) {
                    muteDuringTakeOver();
                }
            }
            dispatch(actions, 0, automaticMedia);
            scheduleStandbyRetirementCheck();
        });
    }

    void syncInitialAudioScore(int audioScore) {
        onMain(() -> {
            hostAudioScore = Math.max(audioScore, SmartRoutingCodec.SCORE_IDLE);
            boolean streaming = hostAudioScore >= SmartRoutingCodec.SCORE_HIJACK_MIN;
            List<SmartRoutingAction> actions = policy.onLocalAudioScoreChanged(
                localBluetoothMac(),
                hostAudioScore,
                streaming,
                localDeviceName(),
                streaming ? "android.media" : "NA"
            );
            if (isActive() && !actions.isEmpty()) {
                dispatch(actions);
            }
        });
    }

    void onHostAudioActivity(int audioScore, boolean enteringCall) {
        onMain(() -> {
            int prevScore = hostAudioScore;
            int normalizedScore = Math.max(audioScore, SmartRoutingCodec.SCORE_IDLE);
            hostAudioScore = normalizedScore;
            // Wearing can follow the playback edge. Never replay old background
            // activity, or claim on wearing alone.
            playBeforeWear = wearCount == 0 && isYieldedToPeer() && isActive()
                    && "shennong".equals(Build.DEVICE) && Build.VERSION.SDK_INT == 37
                    && prevScore < SmartRoutingCodec.SCORE_MEDIA && normalizedScore == SmartRoutingCodec.SCORE_MEDIA
                    ? SystemClock.elapsedRealtime() : -1;
            if (normalizedScore >= SmartRoutingCodec.SCORE_HIJACK_MIN) manualSelection.clear();
            boolean streaming = normalizedScore >= SmartRoutingCodec.SCORE_HIJACK_MIN;
            if (isActive()) {
                List<SmartRoutingAction> scoreUpdates = policy.onLocalAudioScoreChanged(
                    localBluetoothMac(),
                    normalizedScore,
                    streaming,
                    localDeviceName(),
                    streaming ? "android.media" : "NA"
                );
                if (prevScore != normalizedScore) {
                    DiagnosticLog.i(TAG, "SmartRouting localScore " + prevScore + "->" + normalizedScore
                        + " updates=" + scoreUpdates.size());
                }
                if (!scoreUpdates.isEmpty()) {
                    dispatch(scoreUpdates);
                }
            }
            if (!canOperate()) return;
            boolean highPriorityCallOrRing = enteringCall || normalizedScore >= SmartRoutingCodec.SCORE_RINGTONE;
            boolean playbackEligible = isPlaybackTakeOverEligible(normalizedScore);
            long now = SystemClock.elapsedRealtime();
            HeadsetPresence presence = currentPresence(now);
            PlaybackWakeDecision decision;
            synchronized (wakePolicy) {
                decision = wakePolicy.evaluatePlaybackActivity(
                    playbackEligible, highPriorityCallOrRing, presence, bridge.isControlConnected(), now);
            }
            if (decision instanceof PlaybackWakeDecision.None) {
                if (!playbackEligible) main.removeCallbacks(playbackDebounceRunnable);
            } else if (decision instanceof PlaybackWakeDecision.DebounceWait wait) {
                main.removeCallbacks(playbackDebounceRunnable);
                main.postDelayed(playbackDebounceRunnable, wait.getDelayMs());
            } else if (decision instanceof PlaybackWakeDecision.WakeTakeOver) {
                triggerAutoTakeOver(highPriorityCallOrRing);
            }
        });
    }

    static boolean recentMediaStart(long play, long now, int score) {
        return play >= 0 && now >= play && now - play <= TAKEOVER_AUDIO_SOURCE_GRACE_MS
                && score == SmartRoutingCodec.SCORE_MEDIA;
    }

    private boolean isPlaybackTakeOverEligible(int audioScore) {
        if (audioScore >= SmartRoutingCodec.SCORE_MEDIA) return true;
        if (audioScore >= SmartRoutingCodec.SCORE_HIJACK_MIN && bridge.isControlConnected()) {
            return policy.activeRemoteScore(localBluetoothMac()) <= SmartRoutingCodec.SCORE_IDLE;
        }
        return false;
    }

    private boolean keepManualRoute() {
        SmartRoutingSnapshot snap = latestSnapshot;
        return manualSelection.keep(bridge.boundAddress(), SystemClock.elapsedRealtime(),
            hostAudioScore >= SmartRoutingCodec.SCORE_HIJACK_MIN,
            Boolean.TRUE.equals(snap.getOwnsConnection()), snap.getBlockedByReverse());
    }

    private void onAudioRouteConnected() {
        disconnectPendingUntil = 0L;
        synchronized (wakePolicy) { wakePolicy.onReclaimedOrAudioConnected(); }
        scheduleStandbyRetirementCheck();
        if (!isActive()) return;
        if (SystemClock.elapsedRealtime() < takeOverGraceUntil) return;
        String selfMac = localBluetoothMac();
        if (keepManualRoute()) {
            DiagnosticLog.i(TAG, "Preserved explicit idle profile connection during remote media");
            return;
        }
        List<SmartRoutingAction> actions = policy.onLocalAudioConnected(selfMac);
        latestSnapshot = policy.snapshot(selfMac);
        if (actions.isEmpty()) return;
        bridge.onSmartRoutingStateChanged();
        dispatch(actions);
        scheduleStandbyRetirementCheck();
    }

    private void onAudioRouteDisconnected() {
        manualSelection.clear();
        disconnectPendingUntil = 0L;
        if (policy.snapshot(localBluetoothMac()).getYieldedToPeer()) {
            synchronized (wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()); }
        }
        scheduleStandbyRetirementCheck();
    }

    private void onScreenOff() {
        // A playback event already in debounce may be the only edge for a long track.
        // Its callback rechecks activity, presence and competing routes.
        screenOnPreWarmUntil = 0L;
    }

    private void onScreenOn() {
        if (!canOperate()) return;
        if (bridge.isControlConnected() || isAudioConnected() || pendingWake != null) return;
        screenOnPreWarmUntil = SystemClock.elapsedRealtime() + SCREEN_ON_PREWARM_WINDOW_MS;
        maybePreWarmOnScreenOn();
    }

    private void maybePreWarmOnScreenOn() {
        if (!canOperate() || bridge.isControlConnected() || isAudioConnected() || pendingWake != null) {
            screenOnPreWarmUntil = 0L;
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now > screenOnPreWarmUntil || lastKnownOutOfEar) return;
        HeadsetPresence presence = currentPresence(now);
        if (presence.getAllInCase() || !presence.allowsAutoAudioTakeOver(now, false, HeadsetPresence.PRESENCE_FRESH_MS)) {
            return;
        }
        screenOnPreWarmUntil = 0L;
        String addr = bridge.boundAddress();
        ioHandler.post(() -> {
            if (spatialClient != null) spatialClient.setAudioGate(addr, AudioGateMode.BLOCK_STEALTH_CONTROL);
            bridge.requestWake(WakeIntent.STEALTH_CONTROL, false, false);
        });
        scheduleStandbyRetirementCheck();
    }

    private void onAudioRouteActive() {
        if (!mutedForTakeOver) return;
        main.removeCallbacks(unmuteTimeout);
        main.postDelayed(unmuteTimeout, UNMUTE_SETTLE_MS);
    }

    private void evaluateDebouncedPlayback() {
        if (closed || !isPlaybackTakeOverEligible(hostAudioScore) || !canOperate()) return;
        long now = SystemClock.elapsedRealtime();
        HeadsetPresence presence = currentPresence(now);
        PlaybackWakeDecision decision;
        synchronized (wakePolicy) {
            decision = wakePolicy.evaluatePlaybackActivity(true, false, presence, bridge.isControlConnected(), now);
        }
        if (decision instanceof PlaybackWakeDecision.WakeTakeOver) {
            triggerAutoTakeOver(false);
        }
    }

    private void triggerAutoTakeOver(boolean enteringCall) {
        long remainingCooldown = yieldCooldownUntil - SystemClock.elapsedRealtime();
        boolean ready = enteringCall || isReadyForAutoTakeOver();
        if (!ready) return;
        if (!enteringCall && remainingCooldown > 0) {
            main.removeCallbacks(retryPlaybackAfterCooldown);
            main.postDelayed(retryPlaybackAfterCooldown, remainingCooldown + COOLDOWN_RETRY_MARGIN_MS);
            return;
        }
        takeOver(false, false);
    }

    private void retryPendingPlayback() {
        if (closed || !isPlaybackTakeOverEligible(hostAudioScore) || !canOperate()) return;
        if (SystemClock.elapsedRealtime() < yieldCooldownUntil) return;
        long now = SystemClock.elapsedRealtime();
        HeadsetPresence presence = currentPresence(now);
        PlaybackWakeDecision decision;
        synchronized (wakePolicy) {
            decision = wakePolicy.evaluatePlaybackActivity(true, false, presence, bridge.isControlConnected(), now);
        }
        if (decision instanceof PlaybackWakeDecision.WakeTakeOver) {
            takeOver(false, false);
        }
    }

    private void beginOnDemandTakeOver(boolean manual, boolean reverse) {
        long now = SystemClock.elapsedRealtime();
        pendingWake = new PendingWake(manual, reverse, now);
        main.removeCallbacks(expireWakeRunnable);
        main.postDelayed(expireWakeRunnable, ON_DEMAND_WAKE_EXPIRE_MS);
        String addr = bridge.boundAddress();
        boolean idleNoRemotePeers = latestProximity != null
            && (now - latestProximityAt) < PROXIMITY_FRESH_MS
            && latestProximity.getSourceCount() == 0
            && !latestProximity.getRemoteAudioActive();
        ioHandler.post(() -> {
            if (spatialClient != null) {
                spatialClient.setAudioGate(
                    addr,
                    idleNoRemotePeers ? AudioGateMode.ALLOW : AudioGateMode.BLOCK_STEALTH_CONTROL
                );
            }
            if (idleNoRemotePeers) {
                PopupDriver.reconnectProfiles(context, addr);
            }
            if (!bridge.requestWake(WakeIntent.AUDIO_TAKEOVER, manual, reverse)) {
                onMain(this::clearPendingWake);
            }
        });
    }

    private void executePendingTakeOver() {
        PendingWake pending = pendingWake;
        if (pending == null) return;
        clearPendingWake();
        if (!bridge.isControlConnected() || !canOperate()) return;
        String selfMac = localBluetoothMac();
        if (!pending.manual() && !pending.reverse()) {
            int remoteScore = policy.activeRemoteScore(selfMac);
            boolean ambiguousCall = hostAudioScore == SmartRoutingCodec.SCORE_CALL
                && remoteScore == SmartRoutingCodec.SCORE_CALL;
            if (hostAudioScore < SmartRoutingCodec.SCORE_HIJACK_MIN
                    || hostAudioScore < remoteScore
                    || ambiguousCall) {
                synchronized (wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()); }
                String addr = bridge.boundAddress();
                ioHandler.post(() -> {
                    if (spatialClient != null) spatialClient.setAudioGate(addr, AudioGateMode.BLOCK_YIELDED);
                });
                scheduleStandbyRetirementCheck();
                return;
            }
        }
        takeOver(pending.manual(), pending.reverse());
    }

    private void expirePendingWake() {
        PendingWake pending = pendingWake;
        if (pending == null) return;
        if (SystemClock.elapsedRealtime() - pending.requestedAtMs() >= ON_DEMAND_WAKE_EXPIRE_MS) {
            clearPendingWake();
        }
    }

    private void clearPendingWake() {
        pendingWake = null;
        main.removeCallbacks(settleWakeRunnable);
        main.removeCallbacks(expireWakeRunnable);
    }

    private void scheduleStandbyRetirementCheck() {
        main.removeCallbacks(standbyRetireRunnable);
        Long delayMs;
        synchronized (wakePolicy) {
            delayMs = wakePolicy.standbyRetireDelayMs(
                bridge.isControlConnected(),
                isAudioConnected(),
                pendingWake != null || bridge.hasPendingControlWork(),
                SystemClock.elapsedRealtime(),
                wearCount > 0
            );
        }
        if (delayMs != null) {
            main.postDelayed(standbyRetireRunnable, delayMs);
        }
    }

    private void maybeRetireStandby() {
        if (closed || !canOperate()) return;
        Long delayMs;
        synchronized (wakePolicy) {
            delayMs = wakePolicy.standbyRetireDelayMs(
                bridge.isControlConnected(),
                isAudioConnected(),
                pendingWake != null || bridge.hasPendingControlWork(),
                SystemClock.elapsedRealtime(),
                wearCount > 0
            );
        }
        if (delayMs == null) return;
        if (delayMs > 0L) {
            main.postDelayed(standbyRetireRunnable, delayMs);
            return;
        }
        String addr = bridge.boundAddress();
        ioHandler.post(() -> {
            if (spatialClient != null) spatialClient.setAudioGate(addr, AudioGateMode.ALLOW);
            bridge.retireStandby();
        });
    }

    // AACP can report loss of ownership before the next media source is known.
    // Keep the existing transport idle in that interval. A retained A2DP profile
    // does not grant ownership and must never trigger a claim by itself.
    static boolean retainMediaProfiles(String device, int sdk, SmartRoutingSnapshot snap,
                                       int localScore, int peerScore, boolean connected) {
        if (!"shennong".equals(device) || sdk != 37 || !connected || snap == null ||
            !snap.getYieldedToPeer() || Boolean.TRUE.equals(snap.getOwnsConnection()) ||
            snap.getBlockedByReverse() || localScore >= SmartRoutingCodec.SCORE_RINGTONE ||
            peerScore >= SmartRoutingCodec.SCORE_RINGTONE) return false;
        int source = snap.getAudioSourceState();
        return source == SmartRoutingPolicy.AUDIO_SOURCE_NONE ||
               source == SmartRoutingPolicy.AUDIO_SOURCE_MEDIA;
    }

    private void dispatch(List<SmartRoutingAction> actions) {
        dispatch(actions, 0);
    }

    private void dispatch(List<SmartRoutingAction> actions, int peerScore) {
        dispatch(actions, peerScore, false);
    }

    private boolean currentBatch(long epoch, String addr) {
        return controlEpoch == epoch && ReloadLifecycle.isActive() && isActive()
                && !addr.isEmpty() && addr.equalsIgnoreCase(bridge.boundAddress());
    }

    private void dispatch(List<SmartRoutingAction> actions, int peerScore, boolean automaticMedia) {
        if (actions == null || actions.isEmpty()) return;
        boolean claim = actions.contains(SmartRoutingAction.ConnectAudio.INSTANCE);
        if (claim || actions.contains(SmartRoutingAction.DisconnectAudio.INSTANCE)) {
            routeRevision++;
            standby.reset();
            playBeforeWear = -1;
            retryClaim = false;
        }
        long revision = routeRevision;
        long epoch = controlEpoch;
        final boolean mediaYield = actions.contains(SmartRoutingAction.DisconnectAudio.INSTANCE)
                && retainMediaProfiles(Build.DEVICE, Build.VERSION.SDK_INT, latestSnapshot,
                    hostAudioScore, peerScore, isActive());
        List<SmartRoutingAction> async = new ArrayList<>();
        for (SmartRoutingAction action : actions) {
            if (action instanceof SmartRoutingAction.Send) {
                async.add(action);
            } else if (action instanceof SmartRoutingAction.PauseLocalMedia) {
                main.removeCallbacks(retryPlaybackAfterCooldown);
                if (pauseLocalMedia()) {
                    yieldCooldownUntil = SystemClock.elapsedRealtime() + YIELD_COOLDOWN_MS;
                }
            } else if (action instanceof SmartRoutingAction.DisconnectAudio) {
                manualSelection.clear();
                unmuteAfterTakeOver();
                takeOverGraceUntil = 0L;
                if (mediaYield) {
                    main.removeCallbacks(playbackDebounceRunnable);
                    main.removeCallbacks(retryPlaybackAfterCooldown);
                }
                disconnectPendingUntil = SystemClock.elapsedRealtime() + DISCONNECT_PENDING_MS;
                async.add(action);
            } else if (action instanceof SmartRoutingAction.ConnectAudio) {
                disconnectPendingUntil = 0L;
                async.add(action);
            } else if (action instanceof SmartRoutingAction.YieldedToPeer yielded) {
                applyBanner(yieldBanner.onYield(yielded.getPeerHint(), yielded.getReversed(), SystemClock.elapsedRealtime()));
            } else if (action instanceof SmartRoutingAction.ClaimedAudio) {
                manualSelection.clear();
                bridge.beginVolumeClaim();
                applyBanner(yieldBanner.onReclaimedOrDisconnected());
            }
        }
        if (async.isEmpty()) return;
        String addr = bridge.boundAddress();
        ioHandler.post(() -> {
            boolean sentPackets = false;
            for (SmartRoutingAction action : async) {
                if (!currentBatch(epoch, addr) || (claim && revision != routeRevision)) return;
                if (action instanceof SmartRoutingAction.Send send) {
                    for (byte[] packet : send.getPackets()) {
                        if (!currentBatch(epoch, addr) || (claim && revision != routeRevision)) return;
                        if (!bridge.writeAacp(packet)) {
                            DiagnosticLog.w(TAG, "SmartRouting AACP write failed len=" + (packet == null ? 0 : packet.length));
                            if (claim && automaticMedia) {
                                claimFailed(epoch, revision, addr);
                                return;
                            }
                        }
                    }
                    sentPackets = true;
                } else if (action instanceof SmartRoutingAction.DisconnectAudio) {
                    if (spatialClient == null) continue;
                    if (mediaYield) {
                        // A duplicate yield after A2DP has closed must not tear down HFP.
                        if (!spatialClient.yieldMedia(addr)) DiagnosticLog.w(TAG, "Media release unconfirmed");
                    } else spatialClient.setAudioRoute(addr, false, false);
                } else if (action instanceof SmartRoutingAction.ConnectAudio) {
                    if (sentPackets) {
                        try { Thread.sleep(CONNECT_AFTER_HIJACK_MS); } catch (InterruptedException ignored) {}
                    }
                    if (!currentBatch(epoch, addr) || revision != routeRevision) return;
                    var result = spatialClient == null ? null : spatialClient.requestAudioRoute(addr, true, automaticMedia);
                    if (result == null || !result.getBoolean("ok")) {
                        claimFailed(epoch, revision, addr);
                    } else if (result.getBoolean("awaitDisconnect")) {
                        // A queued release is not proof that the old A2DP link can be reused.
                        onMain(() -> {
                            if (currentBatch(epoch, addr) && revision == routeRevision && isAudioConnected()) retryClaim = true;
                        });
                    }
                }
            }
        });
    }

    private void claimFailed(long epoch, long revision, String addr) {
        onMain(() -> {
            if (!currentBatch(epoch, addr) || revision != routeRevision) return;
            // Allow a later playback edge to request ownership again. Never retry in a loop.
            retryClaim = true;
            takeOverGraceUntil = 0;
            unmuteAfterTakeOver();
            DiagnosticLog.w(TAG, "Media claim incomplete; waiting for a new request");
        });
    }

    private boolean pauseLocalMedia() {
        if (audio == null || !audio.isMusicActive()) return false;
        long now = SystemClock.uptimeMillis();
        try {
            audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void muteDuringTakeOver() {
        if (mutedForTakeOver || audio == null || audio.isStreamMute(AudioManager.STREAM_MUSIC)) return;
        try {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
            mutedForTakeOver = true;
            main.removeCallbacks(unmuteTimeout);
            main.postDelayed(unmuteTimeout, TAKEOVER_MUTE_TIMEOUT_MS);
        } catch (RuntimeException ignored) {}
    }

    private void unmuteAfterTakeOver() {
        main.removeCallbacks(unmuteTimeout);
        if (!mutedForTakeOver || audio == null) return;
        mutedForTakeOver = false;
        try {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
        } catch (RuntimeException ignored) {}
    }

    private void applyBanner(SmartRoutingBannerEffect effect) {
        if (effect instanceof SmartRoutingBannerEffect.Show show) {
            bridge.showYieldIsland(show.getPeerHint());
        } else if (effect instanceof SmartRoutingBannerEffect.Dismiss) {
            bridge.dismissYieldIsland();
        }
    }

    private boolean isAudioConnected() {
        if (audioStateKnown) return audioReady;
        String addr = bridge.boundAddress();
        if (addr.isEmpty() || audio == null) return false;
        try {
            for (AudioDeviceInfo info : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (info.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && addr.equalsIgnoreCase(info.getAddress())) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    private HeadsetPresence currentPresence(long nowMs) {
        Map<Integer, Reading> readings = bridge.readings();
        Reading left = readings.get(4);
        Reading right = readings.get(2);
        return HeadsetPresence.Companion.fromReadings(
            bridge.lidOpen(),
            left != null ? left.getCharging() : null,
            right != null ? right.getCharging() : null,
            wearCount >= 0 ? wearCount : null,
            bridge.isControlConnected() ? nowMs : bridge.lastHeardAt()
        );
    }

    private boolean canOperate() {
        return !closed && isSmartRoutingEnabled() && !bridge.boundAddress().isEmpty();
    }

    private boolean isActive() {
        return !closed && bridge.isControlConnected() && isSmartRoutingEnabled();
    }

    private boolean isReadyForAutoTakeOver() {
        return wearCount < 0 || wearCount > 0;
    }

    private boolean isSmartRoutingEnabled() {
        return remotePrefs != null
            && remotePrefs.getBoolean(BluetoothAudioWire.VENDOR_SPOOF_PREFERENCE, false)
            && remotePrefs.getBoolean("smart_routing", false);
    }

    private void onMain(Runnable action) {
        if (closed) return;
        if (Looper.myLooper() == main.getLooper()) action.run();
        else main.post(() -> {
            if (!closed) action.run();
        });
    }

    private void close() {
        closed = true;
        unmuteAfterTakeOver();
        clearPendingWake();
        yieldBanner.reset();
        bridge.dismissYieldIsland();
        main.removeCallbacksAndMessages(null);
        if (receiverRegistered) {
            try { context.unregisterReceiver(systemReceiver); }
            catch (RuntimeException ignored) {}
            receiverRegistered = false;
        }
        ioThread.quitSafely();
    }
}
