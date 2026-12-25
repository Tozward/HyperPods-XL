package io.github.leset0ng.hyperpodsxl.hook;

import static io.github.leset0ng.hyperpodsxl.protocol.ControlCommands.LOUD_SOUND_REDUCTION;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelUuid;
import android.os.SystemClock;
import io.github.leset0ng.hyperpodsxl.protocol.Aacp;
import io.github.leset0ng.hyperpodsxl.protocol.AacpFramer;
import io.github.leset0ng.hyperpodsxl.protocol.AudioGateMode;
import io.github.leset0ng.hyperpodsxl.protocol.Battery;
import io.github.leset0ng.hyperpodsxl.protocol.ControlCommands;
import io.github.leset0ng.hyperpodsxl.protocol.Event;
import io.github.leset0ng.hyperpodsxl.protocol.LoudSoundReduction;
import io.github.leset0ng.hyperpodsxl.protocol.OnDemandRoutingPolicy;
import io.github.leset0ng.hyperpodsxl.protocol.SmartRoutingCodec;
import io.github.leset0ng.hyperpodsxl.protocol.WakeIntent;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Host-resident AACP control session running inside {@code com.xiaomi.bluetooth}.
 * Consumes either {@link NativeAacpHost} or a direct BR/EDR L2CAP PSM 0x1001 socket,
 * owns the {@link ControlCommands} queue/readback state machine, and persists device metadata
 * into Device-Protected Storage so the session survives app termination and device reboot.
 */
@SuppressLint("MissingPermission")
final class HostControlSession {
    private static final String TAG = "HyperPods-XL";
    private static final UUID AACP_UUID = UUID.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a");
    private static final long ATT_TIMEOUT_MS = 5000L;
    private static final long HANDSHAKE_INTERVAL_MS = 30L;
    private static final long KEY_REQUEST_DELAY_MS = 100L;
    private static final long NATIVE_SETTING_READBACK_MS = 500L;
    private static final long SILENT_HANDSHAKE_MS = 5000L;
    private static final long AUDIO_WAIT_MS = 1500L;
    private static final long PHONE_RECHECK_MS = 1500L;
    private static final long ON_DEMAND_PAGE_TIMEOUT_MS = 8000L;
    private static final long NORMAL_PAGE_TIMEOUT_MS = 12000L;
    private static final long DEFERRED_CONTROL_TTL_MS = 30000L;
    private static final int SILENT_RETRIES = 3;

    interface Listener {
        void onStateChanged();
        void onBatteries(List<Battery> batteries);
        void onProximityKeys(String address, byte[] irk, byte[] enc);
        void onHostMessage(int code, String arg);
        void onRawPacket(long session, String address, byte[] packet);
        void onConnectionChanged(boolean connected, boolean forReadback);
        void onWearing(String address, Event.Wearing wearing);
        void onConversationEvent(Event.Conversation conversation);
        void onConversationTunings(Event.ConversationTunings tunings);
        void onControlSetting(int id, int[] values, boolean pending);
        void onControlEvent(Event.Control control);
        void onConnectedDevices(Event.ConnectedDevices devices);
        void onAudioSource(Event.AudioSource source);
        void onSmartRouting(Event.SmartRouting routing);
        void onPageFailed();
        boolean isSmartRoutingYielded();
        boolean isSmartRoutingStandby();
        void onStealthActivity();
    }

    private final Context context;
    private final SharedPreferences remotePrefs;
    private final SharedPreferences hostStorage;
    private final NativeAacpHost nativeAacp;
    private final SpatialBridgeClient spatialClient;
    private final Listener listener;
    private final OnDemandRoutingPolicy wakePolicy;
    private final AttBearerHost attBearer;

    private final HandlerThread ioThread;
    private final Handler ioHandler;
    private final AtomicLong sessionSequence = new AtomicLong();
    private final Object stateLock = new Object();

    private final Map<Integer, int[]> controls = new LinkedHashMap<>();
    private final Set<Integer> pendingIds = new LinkedHashSet<>();
    private LoudSoundRequest loudSoundRequest;
    private int[] equalizer;
    private List<Battery> batteries = Collections.emptyList();
    private volatile String address = "";
    private String model = "";
    private String name = "";
    private String firmware = "";
    private int wearCount = -1;
    private boolean connected;
    private long refreshUntil;

    private volatile boolean closed;
    private volatile boolean linked;
    private volatile Boolean audioConnected;
    private volatile long linkedAt;

    private volatile HostAdaptiveVolume volume;
    private volatile boolean nativeAttached;
    private volatile long nativeSession;
    private volatile long directSession;
    private volatile BluetoothSocket directSocket;
    private volatile BluetoothSocket yieldedDirectSocket;
    private volatile long nativeConnectingUntil;
    private volatile Thread directReadThread;
    private volatile boolean directSettingsReady;
    private volatile boolean nativeReopening;
    private volatile boolean activePageAttempt;
    private volatile int silentRetries;
    private volatile int connectAttempts;
    private volatile boolean connectLoopScheduled;

    private int deferredControlId;
    private int[] deferredControlValues;
    private long deferredControlExpiresAt;

    private Method isConnectedMethod;

    private final ControlCommands commands = new ControlCommands(
        (id, values) -> ControlCommands.allowed(id, values),
        new ControlCommands.Effects() {
            @Override public void accepted(ControlCommands.Command command) {
                synchronized (stateLock) {
                    pendingIds.add(command.getId());
                }
                ioHandler.post(listener::onStateChanged);
            }

            @Override public void completed(ControlCommands.Command command) {
                synchronized (stateLock) {
                    pendingIds.remove(command.getId());
                }
                ioHandler.post(listener::onStateChanged);
            }

            @Override public void adaptiveSent() {
                synchronized (stateLock) {
                    pendingIds.remove(ControlCommands.ADAPTIVE);
                }
                ioHandler.post(listener::onStateChanged);
            }

            @Override public void adaptiveRevoked() {
                synchronized (stateLock) {
                    pendingIds.remove(ControlCommands.ADAPTIVE);
                }
                ioHandler.post(listener::onStateChanged);
            }
        }
    );

    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (closed || !ReloadLifecycle.isActive() || intent == null) return;
            String action = intent.getAction();
            if (action == null) return;
            if (HostAdaptiveVolume.CHANGED.equals(action)) {
                HostAdaptiveVolume current = volume;
                if (current != null) current.changed(intent);
                return;
            }
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (btState == BluetoothAdapter.STATE_ON) {
                    scheduleConnect(0);
                } else if (btState == BluetoothAdapter.STATE_OFF || btState == BluetoothAdapter.STATE_TURNING_OFF) {
                    synchronized (stateLock) { resetLoudSoundLocked(); }
                    closeDirectSocket();
                    listener.onStateChanged();
                }
                return;
            }
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            if (device == null || !matchesBound(device.getAddress())) return;
            if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                linked = true;
                audioConnected = false;
                linkedAt = SystemClock.elapsedRealtime();
                scheduleConnect(0);
                scheduleConnect(AUDIO_WAIT_MS);
            } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                linked = false;
                audioConnected = false;
            } else if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)
                || BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    audioConnected = true;
                    scheduleConnect(0);
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    audioConnected = false;
                    scheduleConnect(0);
                }
            }
        }
    };

    HostControlSession(Context context, SharedPreferences remotePrefs, String initialAddress,
            NativeAacpHost nativeAacp, SpatialBridgeClient spatialClient,
            OnDemandRoutingPolicy wakePolicy, Listener listener) {
        this.context = context.getApplicationContext();
        this.remotePrefs = remotePrefs;
        this.hostStorage = this.context.createDeviceProtectedStorageContext()
            .getSharedPreferences("hyperpods_hub", Context.MODE_PRIVATE);
        this.nativeAacp = nativeAacp;
        this.spatialClient = spatialClient;
        this.wakePolicy = wakePolicy;
        this.attBearer = new AttBearerHost(this.context);
        this.listener = listener;
        try {
            isConnectedMethod = BluetoothDevice.class.getMethod("isConnected");
        } catch (NoSuchMethodException ignored) {}

        this.ioThread = new HandlerThread("hyperpods-aacp-io");
        this.ioThread.start();
        this.ioHandler = new Handler(ioThread.getLooper());

        String resolved = initialAddress != null && !initialAddress.isEmpty()
            ? initialAddress
            : (remotePrefs != null ? remotePrefs.getString("address", "") : "");
        this.address = resolved == null ? "" : resolved;
        restoreCachedMetadata();

        IntentFilter filter = new IntentFilter();
        filter.addAction(HostAdaptiveVolume.CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
        this.context.registerReceiver(btReceiver, filter, null, ioHandler, Context.RECEIVER_EXPORTED);

        ReloadLifecycle.rejectWhile(this::isReadingBack);
        ReloadLifecycle.add(this::close);
        if (!this.address.isEmpty()) {
            scheduleConnect(500L);
        }
    }

    void bind(String newAddress) {
        String normalized = newAddress == null ? "" : newAddress;
        boolean changed;
        synchronized (stateLock) {
            changed = !address.equalsIgnoreCase(normalized);
            if (!changed) return;
            volume = null;
            address = normalized;
            resetLoudSoundLocked();
            connected = false;
            controls.clear();
            pendingIds.clear();
            equalizer = null;
            batteries = Collections.emptyList();
            wearCount = -1;
            refreshUntil = 0L;
            deferredControlId = 0;
            deferredControlValues = null;
            restoreCachedMetadataLocked();
        }
        ioHandler.post(() -> {
            closeDirectSocket();
            nativeAttached = false;
            scheduleConnect(0);
        });
        listener.onStateChanged();
    }

    void syncConfig() {
        String latestAddress = remotePrefs != null ? remotePrefs.getString("address", "") : "";
        if (!latestAddress.isEmpty() && !latestAddress.equalsIgnoreCase(address)) {
            bind(latestAddress);
        }
        startLoudSoundRequest(null, false);
        listener.onStateChanged();
        scheduleConnect(0);
    }

    boolean isConnected() {
        synchronized (stateLock) {
            return connected;
        }
    }

    boolean hasPendingWork() {
        synchronized (stateLock) {
            return deferredControlId != 0 || !pendingIds.isEmpty();
        }
    }

    void touchStealthActivity() {
        synchronized (wakePolicy) {
            wakePolicy.touchStealthActivity(SystemClock.elapsedRealtime());
        }
    }

    boolean isReadingBack() {
        synchronized (stateLock) {
            return refreshUntil > SystemClock.elapsedRealtime();
        }
    }

    boolean usesNativeSocket() {
        return nativeAttached;
    }

    String currentModel() {
        synchronized (stateLock) {
            return model;
        }
    }

    String currentFirmware() {
        synchronized (stateLock) {
            return firmware;
        }
    }

    Integer controlValue(int id) {
        synchronized (stateLock) {
            int[] values = controls.get(id);
            return values != null && values.length > 0 ? values[0] : null;
        }
    }

    int[] currentEqualizer() {
        synchronized (stateLock) {
            return equalizer == null ? null : equalizer.clone();
        }
    }

    // NativeAacpHost callbacks (same-process)

    boolean isDirectSocket(BluetoothSocket socket) {
        return socket != null && directSocket == socket;
    }

    boolean onNativeConnecting(String targetAddress) {
        if (closed || !matchesBound(targetAddress)) return false;
        nativeConnectingUntil = SystemClock.elapsedRealtime() + 5000L;
        BluetoothSocket sock = directSocket;
        if (sock == null) return false;
        yieldedDirectSocket = sock;
        DiagnosticLog.i(TAG, "Yielding Direct L2CAP to HyperOS native L2CAP");
        closeDirectSocket();
        return true;
    }

    private void handleNativeConnected(long session, String targetAddress) {
        if (closed || !matchesBound(targetAddress)) return;
        closeDirectSocket();
        nativeAttached = true;
        nativeSession = session;
        nativeReopening = false;
        boolean wasReadback = markOpened();
        initializeNativeReports();
        if (!wasReadback) {
            ioHandler.postDelayed(() -> {
                if (closed || !nativeAttached || nativeSession != session) return;
                if (!hasNonModeControls()) restartNativeSettings(session);
            }, ControlCommands.READBACK_AFTER_MS);
        }
    }

    void onNativeConnected(long session, String targetAddress) {
        if (closed || !matchesBound(targetAddress)) return;
        ioHandler.post(() -> handleNativeConnected(session, targetAddress));
    }

    void onNativePacket(long session, String targetAddress, byte[] packet) {
        if (closed || packet == null || !matchesBound(targetAddress)) return;
        // High-rate 0x17 motion frames bypass the ioHandler queue: the only consumer is
        // the thread-safe spatial tracker, and a queued hop adds latency at 50-100 Hz.
        if (nativeAttached && nativeSession == session
                && packet.length > 4 && (packet[4] & 0xff) == 0x17) {
            listener.onRawPacket(session, targetAddress, packet);
            return;
        }
        ioHandler.post(() -> {
            if (closed || !matchesBound(targetAddress)) return;
            if (!nativeAttached || nativeSession != session) {
                handleNativeConnected(session, targetAddress);
            }
            handlePacket(packet, session);
        });
    }

    void onNativeDisconnected(long session, String targetAddress) {
        if (closed || !matchesBound(targetAddress)) return;
        ioHandler.post(() -> {
            if (!nativeAttached || nativeSession != session) return;
            nativeAttached = false;
            nativeReopening = false;
            handleDisconnected("Native AACP closed");
            scheduleConnect(500L);
        });
    }

    // Control commands

    boolean enqueuePanelCommand(String command, int value) {
        int id = switch (command == null ? "" : command) {
            case "anc" -> 0x0d;
            case "adaptive" -> ControlCommands.ADAPTIVE;
            case "conversation" -> ControlCommands.CONVERSATION;
            case "ear_detection" -> 0x0a;
            case "one_bud_anc" -> 0x1b;
            case "off_mode" -> 0x34;
            default -> 0;
        };
        if (id == 0) return false;
        List<Integer> current;
        synchronized (stateLock) {
            int[] existing = controls.get(id);
            current = toList(existing);
        }
        List<Integer> values = ControlCommands.valuesForWrite(id, value, current);
        return enqueueControl(id, toArray(values));
    }

    boolean enqueueControl(int id, int[] rawValues) {
        if (closed || rawValues == null || rawValues.length == 0) return false;
        List<Integer> values = toList(rawValues);
        synchronized (wakePolicy) {
            wakePolicy.touchStealthActivity(SystemClock.elapsedRealtime());
        }

        if (id == LOUD_SOUND_REDUCTION) {
            if (ControlCommands.allowed(id, values) && startLoudSoundRequest(values.get(0), false)) return true;
            listener.onHostMessage(HubWire.MSG_CONTROL_REJECTED, "Loud Sound Reduction");
            return false;
        }

        if (id == ControlCommands.MODE && !values.isEmpty() && (values.get(0) == 2 || values.get(0) == 4)) {
            List<Integer> singleEarAnc;
            int currentWear;
            synchronized (stateLock) {
                singleEarAnc = controls.containsKey(0x1b) ? toList(controls.get(0x1b)) : null;
                currentWear = wearCount;
            }
            if (singleEarAnc != null && !singleEarAnc.isEmpty() && singleEarAnc.get(0) == 2 && currentWear == 1) {
                listener.onHostMessage(HubWire.MSG_CONTROL_REJECTED, "Single-ear ANC disabled");
                return false;
            }
        }

        boolean isConnectedNow;
        boolean readingBackNow;
        Map<Integer, List<Integer>> snapshotMap;
        Set<Integer> pendingSnapshot;
        List<Integer> eqSnapshot;
        synchronized (stateLock) {
            isConnectedNow = connected;
            readingBackNow = refreshUntil > SystemClock.elapsedRealtime();
            snapshotMap = copyControlsAsListMapLocked();
            pendingSnapshot = new LinkedHashSet<>(pendingIds);
            eqSnapshot = equalizer == null ? null : toList(equalizer);
        }

        boolean settingsReady = nativeAttached || (directSocket != null && directSettingsReady);
        boolean smartRoutingEnabled = isSmartRoutingEnabled();
        boolean allowDirectModeWrite = isConnectedNow && id == ControlCommands.MODE
            && !snapshotMap.containsKey(id) && !address.isEmpty() && smartRoutingEnabled && settingsReady;
        boolean awaitWakeOrReadback = !isConnectedNow || (!snapshotMap.containsKey(id) && !allowDirectModeWrite);

        if (awaitWakeOrReadback && !address.isEmpty() && smartRoutingEnabled
            && (id == ControlCommands.MODE || id == ControlCommands.ADAPTIVE || id == ControlCommands.CONVERSATION)) {
            synchronized (stateLock) {
                deferredControlId = id;
                deferredControlValues = rawValues.clone();
                deferredControlExpiresAt = SystemClock.elapsedRealtime() + DEFERRED_CONTROL_TTL_MS;
            }
            if (!isConnectedNow) requestWake(WakeIntent.STEALTH_CONTROL, true, false);
            listener.onStealthActivity();
            return true;
        }

        if (allowDirectModeWrite) {
            snapshotMap.put(id, Collections.singletonList(0));
        }

        ControlCommands.View view = new ControlCommands.View(
            isConnectedNow, readingBackNow, snapshotMap, pendingSnapshot, eqSnapshot);
        ControlCommands.Admission admission = commands.enqueue(id, values, view);
        if (admission instanceof ControlCommands.Admission.Accepted accepted) {
            ControlCommands.Command cmd = accepted.getCommand();
            if (cmd.getId() == 0x28 && rawValues.length > 0) {
                listener.onControlSetting(0x28, rawValues, true);
            }
            ioHandler.post(() -> sendCommand(cmd));
            return true;
        }
        if (admission instanceof ControlCommands.Admission.Unchanged) {
            return true;
        }
        if (admission instanceof ControlCommands.Admission.Rejected rejected) {
            listener.onHostMessage(HubWire.MSG_CONTROL_REJECTED, rejected.getReason().name());
        }
        return false;
    }

    boolean enqueueEqualizer(int[] rawValues) {
        return enqueueControl(ControlCommands.EQUALIZER, rawValues);
    }

    boolean enqueueCallControl(int[] rawValues) {
        return enqueueControl(ControlCommands.CALL, rawValues);
    }

    void reconnectIfClosed() {
        ioHandler.post(() -> {
            if (!nativeAttached && directSocket == null) {
                scheduleConnect(0);
            }
        });
    }

    void reconnectNow() {
        ioHandler.post(() -> {
            if (nativeAttached && nativeAacp != null) {
                restartNativeSettings(nativeSession);
            } else {
                closeDirectSocket();
                scheduleConnect(0);
            }
        });
    }

    void beginVolumeClaim() {
        HostAdaptiveVolume current = volume;
        if (current != null) current.beginClaim();
    }

    void confirmVolumeSource() {
        HostAdaptiveVolume current = volume;
        if (current != null) current.confirmSource();
    }

    boolean volumeSettingPending() {
        synchronized (stateLock) { return pendingIds.contains(HostAdaptiveVolume.PERSONALIZED); }
    }

    boolean isVolumeSession(HostAdaptiveVolume expected, String target) {
        synchronized (stateLock) {
            return !closed && ReloadLifecycle.isActive() && connected && volume == expected && matchesBound(target);
        }
    }

    boolean writeRawPacket(byte[] packet) {
        if (closed || packet == null || packet.length == 0) return false;
        try {
            writePacket(packet);
            return true;
        } catch (IOException error) {
            return false;
        }
    }

    boolean requestWake(WakeIntent intent, boolean manual, boolean reverse) {
        long now = SystemClock.elapsedRealtime();
        boolean accepted;
        synchronized (wakePolicy) {
            accepted = wakePolicy.requestWake(intent, now, manual, reverse);
        }
        if (accepted) {
            DiagnosticLog.i(TAG, "Host OnDemand wake requested: intent=" + intent + " manual=" + manual + " reverse=" + reverse);
            scheduleConnect(0);
        }
        return accepted;
    }

    /** Clears audio gates on ioHandler before triggering OS A2DP/HFP profile connection. */
    void connectAudioAndControl(String targetAddress) {
        if (closed || targetAddress == null || targetAddress.isEmpty()) return;
        synchronized (wakePolicy) {
            wakePolicy.onReclaimedOrAudioConnected();
        }
        ioHandler.post(() -> {
            if (closed || !matchesBound(targetAddress)) return;
            if (spatialClient != null) {
                spatialClient.setAudioGate(targetAddress, AudioGateMode.ALLOW);
            }
            PopupDriver.reconnectProfiles(context, targetAddress);
            if (!nativeAttached && directSocket == null) {
                scheduleConnect(0);
            }
        });
    }

    /** Arms stealth ACL+AACP pre-warm while keeping speaker audio unhijacked until wearing. */
    void requestStealthPreWarm(String targetAddress) {
        if (closed || targetAddress == null || targetAddress.isEmpty()) return;
        ioHandler.post(() -> {
            if (closed || !matchesBound(targetAddress)) return;
            if (spatialClient != null) {
                spatialClient.setAudioGate(targetAddress, AudioGateMode.BLOCK_STEALTH_CONTROL);
            }
            requestWake(WakeIntent.STEALTH_CONTROL, false, false);
        });
    }

    boolean retireStandby() {
        synchronized (wakePolicy) {
            wakePolicy.onStandbyRetired();
        }
        synchronized (stateLock) {
            deferredControlId = 0;
            deferredControlValues = null;
        }
        boolean nativeRetired = nativeAacp == null || nativeAacp.retireStandby();
        closeDirectSocket();
        return nativeRetired;
    }

    HubBundles.Control buildControlSnapshot(boolean audioRoute, int spatialMode, boolean spatialAvailable,
            boolean spatialPending, boolean spatialCalibrated) {
        synchronized (stateLock) {
            int[] pend = new int[pendingIds.size()];
            int i = 0;
            for (Integer id : pendingIds) pend[i++] = id;
            boolean ancPending = pendingIds.contains(ControlCommands.MODE) || pendingIds.contains(ControlCommands.ADAPTIVE);
            long activeRefreshUntil = refreshUntil > SystemClock.elapsedRealtime() ? refreshUntil : 0L;
            return new HubBundles.Control(
                connected, model, name, firmware, batteries, controls, ancPending, activeRefreshUntil,
                audioRoute, spatialMode, spatialAvailable, spatialPending, spatialCalibrated,
                wearCount, equalizer, pend
            );
        }
    }

    // Internal command execution & readback

    private void sendCommand(ControlCommands.Command command) {
        if (closed) return;
        Map<Integer, List<Integer>> snapshot;
        synchronized (stateLock) {
            snapshot = copyControlsAsListMapLocked();
        }
        ControlCommands.Send decision = commands.beforeSend(command, snapshot);
        if (decision != ControlCommands.Send.SEND) return;

        int id = command.getId();
        if (id == HearingProtection.TOGGLE) {
            boolean valid;
            synchronized (stateLock) {
                valid = HearingProtection.canSend(controls, model, connected, command.getValues());
            }
            if (!valid) {
                commands.complete(command);
                return;
            }
        }
        try {
            byte[] packet = id == ControlCommands.EQUALIZER
                ? Aacp.INSTANCE.equalizer(command.getValues())
                : Aacp.INSTANCE.control(id, command.getValues());
            writePacket(packet);
            if (!commands.sent(command)) return;

            long readbackDelay = nativeAttached
                ? (id == ControlCommands.MODE ? ControlCommands.READBACK_AFTER_MS : NATIVE_SETTING_READBACK_MS)
                : ControlCommands.READBACK_AFTER_MS;

            ioHandler.postDelayed(() -> {
                if (closed || !commands.isCurrent(command)) return;
                // Never resend a protection change or restart a music session.
                // Only an actual matching report can confirm it.
                if (id == HearingProtection.TOGGLE) return;
                if (nativeAttached) {
                    if (id == ControlCommands.CONVERSATION) {
                        // Avoid restarting AirCore's native AACP session for conversation awareness;
                        // tearing down the link makes Control Center drop listening mode and reload.
                        int[] written = toArray(command.getValues());
                        synchronized (stateLock) {
                            controls.put(ControlCommands.CONVERSATION, written);
                        }
                        commands.complete(command);
                        listener.onControlSetting(ControlCommands.CONVERSATION, written, false);
                        listener.onStateChanged();
                        DiagnosticLog.i(TAG, "Settled native conversation awareness without session restart");
                        return;
                    }
                    restartNativeSettings(nativeSession);
                } else if (directSocket != null) {
                    if (isInSmartRoutingStandby()) {
                        try {
                            writePacket(Aacp.INSTANCE.notifications());
                            byte[] retryPacket = id == ControlCommands.EQUALIZER
                                ? Aacp.INSTANCE.equalizer(command.getValues())
                                : Aacp.INSTANCE.control(id, command.getValues());
                            writePacket(retryPacket);
                        } catch (IOException ignored) {}
                        return;
                    }
                    if (!commands.claimReadback(command)) return;
                    try {
                        prepareReadback(directSession);
                        closeDirectSocket();
                        scheduleConnect(0);
                    } finally {
                        commands.releaseReadback();
                    }
                }
            }, readbackDelay);

            ioHandler.postDelayed(() -> {
                if (!closed && commands.complete(command)) {
                    listener.onHostMessage(HubWire.MSG_CONTROL_TIMEOUT, "0x" + Integer.toHexString(id));
                }
            }, ControlCommands.CONFIRM_TIMEOUT_MS);
        } catch (IOException | RuntimeException error) {
            commands.complete(command);
            DiagnosticLog.w(TAG, "Host control send failed for 0x" + Integer.toHexString(id), error);
        }
    }

    private void writePacket(byte[] packet) throws IOException {
        if (nativeAttached && nativeAacp != null) {
            if (!nativeAacp.writePacket(address, nativeSession, packet)) {
                throw new IOException("Native AACP write failed");
            }
            return;
        }
        BluetoothSocket sock = directSocket;
        if (sock == null || !sock.isConnected()) {
            throw new IOException("Direct AACP socket not connected");
        }
        OutputStream out = sock.getOutputStream();
        synchronized (sock) {
            out.write(packet);
            out.flush();
        }
    }

    private void initializeNativeReports() {
        try {
            writePacket(Aacp.INSTANCE.features());
            writePacket(Aacp.INSTANCE.notifications());
            writePacket(Aacp.INSTANCE.keyRequest(1));
            writePacket(Aacp.INSTANCE.keyRequest(4));
        } catch (IOException ignored) {}
    }

    private void restartNativeSettings(long expectedSession) {
        if (!nativeAttached || nativeSession != expectedSession || nativeAacp == null) return;
        if (isInSmartRoutingStandby()) {
            DiagnosticLog.i(TAG, "Skipped native AACP readback restart during Smart Routing standby");
            return;
        }
        if (nativeReopening) return;
        nativeReopening = true;
        long deadline = prepareReadback(expectedSession);
        if (!nativeAacp.restartSession(address, expectedSession)) {
            commands.cancelReadback(expectedSession);
            synchronized (stateLock) {
                if (refreshUntil == deadline) refreshUntil = 0L;
            }
            nativeReopening = false;
            listener.onStateChanged();
        }
    }

    private long prepareReadback(long session) {
        commands.prepareReadback(session);
        long until = SystemClock.elapsedRealtime() + ControlCommands.READBACK_WINDOW_MS;
        synchronized (stateLock) {
            refreshUntil = until;
        }
        listener.onStateChanged();
        ioHandler.postDelayed(() -> {
            boolean cleared = false;
            synchronized (stateLock) {
                if (refreshUntil == until) {
                    refreshUntil = 0L;
                    if (!connected) {
                        controls.clear();
                        equalizer = null;
                    }
                    cleared = true;
                }
            }
            if (cleared) {
                commands.cancelReadback(session);
                nativeReopening = false;
                listener.onStateChanged();
            }
        }, ControlCommands.READBACK_WINDOW_MS);
        return until;
    }

    // Direct L2CAP connection loop (runs on ioHandler + directReadThread)

    private void scheduleConnect(long delayMs) {
        if (closed || !ReloadLifecycle.isActive()) return;
        ioHandler.postDelayed(() -> {
            if (closed || !ReloadLifecycle.isActive()) return;
            if (connectLoopScheduled) return;
            connectLoopScheduled = true;
            try {
                tryConnectDirect();
            } finally {
                connectLoopScheduled = false;
            }
        }, delayMs);
    }

    private void tryConnectDirect() {
        if (closed || nativeAttached || directSocket != null) return;
        long nowWait = nativeConnectingUntil - SystemClock.elapsedRealtime();
        if (nowWait > 0L) {
            scheduleConnect(Math.min(nowWait, 1000L));
            return;
        }
        String targetAddr;
        synchronized (stateLock) {
            targetAddr = address;
        }
        if (targetAddr.isEmpty()) return;

        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return;

        BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(targetAddr);
        } catch (IllegalArgumentException error) {
            return;
        }

        long now = SystemClock.elapsedRealtime();
        boolean currentlyLinked = isDeviceConnected(device);
        boolean allowPage;
        WakeIntent currentIntent;
        synchronized (wakePolicy) {
            allowPage = wakePolicy.shouldAllowPage(currentlyLinked, now);
            currentIntent = wakePolicy.getIntent();
        }
        if (!allowPage) {
            activePageAttempt = false;
            return;
        }

        boolean isOnDemandWake = currentIntent != WakeIntent.PASSIVE;
        boolean isOnDemandPage = !currentlyLinked && isOnDemandWake;
        if (currentlyLinked && !isOnDemandWake) {
            long audioWait = linkedAt + AUDIO_WAIT_MS - now;
            if (Boolean.FALSE.equals(audioConnected) && audioWait > 0) {
                scheduleConnect(audioWait);
                return;
            }
            if (!isSmartRoutingEnabled() && Boolean.FALSE.equals(audioConnected)) {
                scheduleConnect(PHONE_RECHECK_MS);
                return;
            }
        }

        if (nativeAacp != null) {
            try {
                int route = nativeAacp.route(targetAddr, isOnDemandWake);
                if (route != HubWire.AACP_DIRECT) {
                    scheduleConnect(PHONE_RECHECK_MS);
                    return;
                }
            } catch (ReflectiveOperationException error) {
                scheduleConnect(PHONE_RECHECK_MS);
                return;
            }
        }

        activePageAttempt = isOnDemandPage;
        if (currentIntent == WakeIntent.STEALTH_CONTROL && spatialClient != null) {
            spatialClient.setAudioGate(targetAddr, AudioGateMode.BLOCK_STEALTH_CONTROL);
        }

        BluetoothSocket opened;
        try {
            opened = createL2capSocket(adapter, device, Aacp.PSM, AACP_UUID);
            DiagnosticLog.i(TAG, "Direct L2CAP connecting onDemand=" + isOnDemandWake + " page=" + isOnDemandPage);
        } catch (IOException error) {
            DiagnosticLog.w(TAG, "Direct L2CAP socket creation failed", error);
            return;
        }

        long session = sessionSequence.incrementAndGet();
        directSocket = opened;
        directSession = session;
        directSettingsReady = false;

        Thread reader = new Thread(() -> runDirectSocketLoop(opened, session, targetAddr, isOnDemandWake, isOnDemandPage),
            "hyperpods-aacp-rx-" + session);
        directReadThread = reader;
        reader.start();
    }

    private void runDirectSocketLoop(BluetoothSocket socket, long session, String targetAddr,
            boolean isOnDemandWake, boolean isOnDemandPage) {
        long pageTimeoutMs = isOnDemandPage ? ON_DEMAND_PAGE_TIMEOUT_MS : NORMAL_PAGE_TIMEOUT_MS;
        Runnable pageTimeoutTask = () -> {
            if (!socket.isConnected()) closeQuietly(socket);
        };
        ioHandler.postDelayed(pageTimeoutTask, pageTimeoutMs);

        AtomicBoolean received = new AtomicBoolean(false);
        AtomicBoolean settled = new AtomicBoolean(false);
        AtomicBoolean silent = new AtomicBoolean(false);
        boolean opened = false;
        Runnable watchdogTask = null;

        try {
            socket.connect();
            ioHandler.removeCallbacks(pageTimeoutTask);
            if (closed || nativeAttached) return;
            DiagnosticLog.i(TAG, "Direct L2CAP connected session=" + session);

            synchronized (wakePolicy) {
                wakePolicy.onPageSucceeded(SystemClock.elapsedRealtime());
            }
            activePageAttempt = false;

            List<byte[]> setup = Aacp.INSTANCE.settingsRequest();
            for (int i = 0; i < setup.size(); i++) {
                if (i > 0) Thread.sleep(HANDSHAKE_INTERVAL_MS);
                writePacket(setup.get(i));
            }
            directSettingsReady = true;
            opened = true;
            markOpened();
            ioHandler.postDelayed(() -> {
                if (closed || nativeAttached || directSocket != socket) return;
                try {
                    writePacket(Aacp.INSTANCE.keyRequest(1));
                    writePacket(Aacp.INSTANCE.keyRequest(4));
                } catch (IOException ignored) {}
            }, KEY_REQUEST_DELAY_MS);
            ioHandler.postDelayed(this::flushDeferredControlIfReady, 120L);

            watchdogTask = () -> {
                if (closed || directSocket != socket || settled.get()) return;
                if (!received.get()) {
                    DiagnosticLog.w(TAG, "Direct L2CAP silent handshake timeout session=" + session);
                    silent.set(true);
                    closeQuietly(socket);
                }
            };
            ioHandler.postDelayed(watchdogTask, SILENT_HANDSHAKE_MS);

            InputStream in = socket.getInputStream();
            AacpFramer framer = new AacpFramer();
            byte[] buffer = new byte[65536];
            while (!closed && !nativeAttached && directSocket == socket) {
                int count = in.read(buffer);
                if (count <= 0) throw new IOException("Direct AACP stream EOF");
                received.set(true);
                List<byte[]> frames = framer.feed(Arrays.copyOf(buffer, count));
                for (byte[] frame : frames) {
                    if (handlePacket(frame, session) && !settled.getAndSet(true)) {
                        ioHandler.removeCallbacks(watchdogTask);
                        silentRetries = 0;
                        connectAttempts = 0;
                    }
                }
            }
        } catch (Exception error) {
            if (closed) return;
            boolean yieldedToNative = yieldedDirectSocket == socket;
            if (yieldedToNative) {
                yieldedDirectSocket = null;
                activePageAttempt = false;
            } else if (activePageAttempt) {
                activePageAttempt = false;
                synchronized (wakePolicy) {
                    wakePolicy.onPageFailed(SystemClock.elapsedRealtime());
                }
                if (spatialClient != null) {
                    AudioGateMode fallbackGate = listener.isSmartRoutingYielded()
                        ? AudioGateMode.BLOCK_YIELDED : AudioGateMode.ALLOW;
                    spatialClient.setAudioGate(targetAddr, fallbackGate);
                }
                listener.onPageFailed();
            } else if (!opened && isOnDemandWake && connectAttempts >= 1) {
                if (spatialClient != null) {
                    AudioGateMode fallbackGate = listener.isSmartRoutingYielded()
                        ? AudioGateMode.BLOCK_YIELDED : AudioGateMode.ALLOW;
                    spatialClient.setAudioGate(targetAddr, fallbackGate);
                }
                listener.onPageFailed();
            }
            handleDisconnected(yieldedToNative ? "Yielded to native AACP" : error.getMessage());
        } finally {
            ioHandler.removeCallbacks(pageTimeoutTask);
            if (watchdogTask != null) ioHandler.removeCallbacks(watchdogTask);
            closeQuietly(socket);
            if (directSocket == socket) {
                directSocket = null;
                directSettingsReady = false;
            }
            if (yieldedDirectSocket == socket) {
                yieldedDirectSocket = null;
            }
            if (!closed && !nativeAttached) {
                long nativeWait = nativeConnectingUntil - SystemClock.elapsedRealtime();
                if (nativeWait > 0L) {
                    scheduleConnect(nativeWait + 200L);
                } else if (silent.get() && silentRetries < SILENT_RETRIES) {
                    long backoff = 2000L << silentRetries++;
                    scheduleConnect(backoff);
                } else {
                    connectAttempts++;
                    if (connectAttempts < 2) {
                        long retryDelay = (!received.get() && isOnDemandWake && !isOnDemandPage) ? 250L : 2000L;
                        scheduleConnect(retryDelay);
                    }
                }
            }
        }
    }

    private boolean markOpened() {
        synchronized (wakePolicy) {
            wakePolicy.onPageSucceeded(SystemClock.elapsedRealtime());
        }
        boolean wasReadback = commands.opened();
        synchronized (stateLock) {
            resetLoudSoundLocked();
            HearingProtection.clearReports(controls);
            connected = true;
            if (spatialClient != null) {
                volume = new HostAdaptiveVolume(this, address, ioHandler, context.getSystemService(AudioManager.class), spatialClient);
            }
        }
        listener.onConnectionChanged(true, wasReadback);
        attBearer.start(address);
        startLoudSoundRequest(null, false);
        listener.onStateChanged();
        return wasReadback;
    }

    private void handleDisconnected(String reason) {
        final boolean[] preserved = new boolean[1];
        commands.disconnected(preserve -> {
            preserved[0] = preserve;
            synchronized (stateLock) {
                volume = null;
                connected = false;
                resetLoudSoundLocked();
                HearingProtection.clearReports(controls);
                boolean keepRefresh = preserve && refreshUntil > SystemClock.elapsedRealtime();
                if (!keepRefresh) {
                    controls.clear();
                    equalizer = null;
                    refreshUntil = 0L;
                    pendingIds.clear();
                } else {
                    pendingIds.remove(ControlCommands.ADAPTIVE);
                }
            }
            return kotlin.Unit.INSTANCE;
        });
        listener.onConnectionChanged(false, preserved[0]);
        listener.onStateChanged();
        if (!preserved[0]) {
            attBearer.stop();
            DiagnosticLog.i(TAG, "Host AACP disconnected: " + (reason == null ? "closed" : reason));
        }
    }

    /** Returns true once the headset reports settings or identity. */
    private boolean handlePacket(byte[] packet, long session) {
        listener.onRawPacket(session, address, packet);
        if (packet.length > 4 && (packet[4] & 0xff) == 0x17) {
            return false;
        }
        Event event = Aacp.INSTANCE.decode(packet);
        if (event == null) return false;

        if (event instanceof Event.AdaptiveVolume target) {
            HostAdaptiveVolume current = volume;
            if (current != null) current.event(target);
            return false;
        }
        if (event instanceof Event.VolumeDrc drc) {
            HostAdaptiveVolume current = volume;
            if (current != null) current.event(drc);
            else DiagnosticLog.i("HyperPods-Audio", "Volume DRC version=" + drc.getVersion() + " mode=" + drc.getMode());
            return false;
        }

        if (event instanceof Event.Information info) {
            synchronized (stateLock) {
                if (!info.getName().isEmpty()) name = info.getName();
                if (!info.getModel().isEmpty() && !info.getModel().equals(model)) {
                    resetLoudSoundLocked();
                    model = info.getModel();
                }
                if (!info.getFirmware().isEmpty()) firmware = info.getFirmware();
                persistMetadataLocked();
            }
            if (nativeAacp != null && !info.getModel().isEmpty()) {
                nativeAacp.rememberModel(info.getModel());
            }
            startLoudSoundRequest(null, false);
            listener.onStateChanged();
            return true;
        }

        if (event instanceof Event.Control ctrl) {
            int id = ctrl.getId();
            int[] values = toArray(ctrl.getValue());
            boolean endedReadback = commands.endsReadback(id, session);
            synchronized (stateLock) {
                controls.put(id, values);
                if (endedReadback) refreshUntil = 0L;
                if (id == 0x0d && values.length > 0 && values[0] >= 1 && values[0] <= 4 && !address.isEmpty()) {
                    hostStorage.edit().putInt("cached_anc_" + address, values[0]).apply();
                } else if (id == 0x34 && values.length > 0 && values[0] >= 1 && values[0] <= 2 && !address.isEmpty()) {
                    hostStorage.edit().putInt("cached_off_" + address, values[0]).apply();
                } else if (id == 0x1b && values.length > 0 && values[0] >= 1 && values[0] <= 2 && !address.isEmpty()) {
                    hostStorage.edit().putInt("cached_one_bud_anc_" + address, values[0]).apply();
                }
            }
            commands.onControl(id, ctrl.getValue());
            boolean pendingNow;
            synchronized (stateLock) {
                pendingNow = pendingIds.contains(id);
            }
            HostAdaptiveVolume current = volume;
            if (current != null && (id == HostAdaptiveVolume.PERSONALIZED || id == SmartRoutingCodec.OWNS_CONNECTION_ID)) current.event(ctrl);
            listener.onControlSetting(id, values, pendingNow);
            listener.onControlEvent(ctrl);
            flushDeferredControlIfReady();
            listener.onStateChanged();
            return true;
        }

        if (event instanceof Event.Equalizer eq) {
            int[] values = new int[]{eq.getState(), eq.getLow(), eq.getMid(), eq.getHigh()};
            synchronized (stateLock) {
                equalizer = values;
            }
            commands.onEqualizer(toList(values));
            listener.onStateChanged();
            return false;
        }

        if (event instanceof Event.Batteries bat) {
            synchronized (stateLock) {
                batteries = new ArrayList<>(bat.getValues());
            }
            listener.onBatteries(bat.getValues());
            listener.onStateChanged();
            return true;
        }

        if (event instanceof Event.Wearing wear) {
            synchronized (stateLock) {
                wearCount = wear.getInEarCount();
            }
            listener.onWearing(address, wear);
            listener.onStateChanged();
            return false;
        }

        if (event instanceof Event.Conversation conv) {
            listener.onConversationEvent(conv);
            return false;
        }
        if (event instanceof Event.ConversationTunings tunings) {
            listener.onConversationTunings(tunings);
            return false;
        }

        if (event instanceof Event.Keys keys) {
            byte[] irk = keys.getValues().get(1);
            byte[] enc = keys.getValues().get(4);
            if (!address.isEmpty() && (irk != null || enc != null)) {
                listener.onProximityKeys(address, irk, enc);
            }
            return false;
        }

        if (event instanceof Event.ConnectedDevices devices) {
            listener.onConnectedDevices(devices);
            return true;
        }

        if (event instanceof Event.AudioSource source) {
            listener.onAudioSource(source);
            return true;
        }

        if (event instanceof Event.SmartRouting routing) {
            listener.onSmartRouting(routing);
            return true;
        }

        return false;
    }

    private void flushDeferredControlIfReady() {
        int id;
        int[] values;
        synchronized (stateLock) {
            if (deferredControlId == 0 || deferredControlValues == null) return;
            if (SystemClock.elapsedRealtime() > deferredControlExpiresAt) {
                deferredControlId = 0;
                deferredControlValues = null;
                return;
            }
            if (!connected || refreshUntil > SystemClock.elapsedRealtime()) return;
            if (deferredControlId != ControlCommands.MODE && !controls.containsKey(deferredControlId)) return;
            id = deferredControlId;
            values = deferredControlValues;
            deferredControlId = 0;
            deferredControlValues = null;
        }
        enqueueControl(id, values);
    }

    // BR/EDR ATT has its own socket and responses. Never restart AACP to confirm an ATT write.
    // The characteristic has no reliable notifications. A returning app needs a fresh reading.
    void refreshLoudSoundReduction() {
        ioHandler.post(() -> startLoudSoundRequest(null, true));
    }

    private boolean canUseLoudSoundLocked() {
        return !closed && connected && !address.isEmpty() && LoudSoundReduction.supported(model)
            && remotePrefs != null && remotePrefs.getBoolean(BluetoothAudioWire.VENDOR_SPOOF_PREFERENCE, false);
    }

    private void resetLoudSoundLocked() {
        LoudSoundRequest request = loudSoundRequest;
        loudSoundRequest = null;
        controls.remove(LOUD_SOUND_REDUCTION);
        pendingIds.remove(LOUD_SOUND_REDUCTION);
        if (request != null) {
            ioHandler.removeCallbacks(request.timeout);
            ioHandler.post(() -> closeQuietly(request.socket));
        }
    }

    private boolean startLoudSoundRequest(Integer target, boolean forceRead) {
        LoudSoundRequest request;
        boolean hasReading;
        synchronized (stateLock) {
            if (!canUseLoudSoundLocked()) {
                resetLoudSoundLocked();
                return false;
            }
            if (loudSoundRequest != null) return false;
            hasReading = controls.containsKey(LOUD_SOUND_REDUCTION);
            if (target == null && hasReading && !forceRead) return false;
            if (target != null && (!hasReading || refreshUntil > SystemClock.elapsedRealtime())) return false;
            if (hasReading) pendingIds.add(LOUD_SOUND_REDUCTION);
            request = new LoudSoundRequest(address, target);
            loudSoundRequest = request;
            ioHandler.postDelayed(request.timeout, ATT_TIMEOUT_MS);
        }
        if (hasReading) listener.onStateChanged();
        new Thread(request, "hyperpods-att").start();
        return true;
    }

    private final class LoudSoundRequest implements Runnable {
        final String deviceAddress;
        final Integer target;
        volatile BluetoothSocket socket;
        final Runnable timeout = () -> {
            closeQuietly(socket);
            finish(null);
        };

        LoudSoundRequest(String deviceAddress, Integer target) {
            this.deviceAddress = deviceAddress;
            this.target = target;
        }

        @Override public void run() {
            Integer value = null;
            try {
                synchronized (stateLock) {
                    if (loudSoundRequest != this || !canUseLoudSoundLocked()) return;
                }
                value = attBearer.exchangeLoudSound(deviceAddress, target,
                    (adapter, addr) -> {
                        BluetoothSocket created = createL2capSocket(adapter, adapter.getRemoteDevice(addr),
                            LoudSoundReduction.PSM, new UUID(0, 0));
                        this.socket = created;
                        return created;
                    });
            } catch (IOException | RuntimeException error) {
                DiagnosticLog.w(TAG, "Loud Sound Reduction ATT exchange failed", error);
            } finally {
                finish(value);
            }
        }

        private void finish(Integer value) {
            synchronized (stateLock) {
                if (loudSoundRequest != this) return;
                ioHandler.removeCallbacks(timeout);
                loudSoundRequest = null;
                pendingIds.remove(LOUD_SOUND_REDUCTION);
                if (!canUseLoudSoundLocked()) controls.remove(LOUD_SOUND_REDUCTION);
                else if (value != null) controls.put(LOUD_SOUND_REDUCTION, new int[]{value});
            }
            if (target != null && !target.equals(value)) {
                listener.onHostMessage(HubWire.MSG_CONTROL_TIMEOUT, "Loud Sound Reduction");
            }
            listener.onStateChanged();
        }
    }

    private static BluetoothSocket createL2capSocket(BluetoothAdapter adapter, BluetoothDevice device,
            int psm, UUID service) throws IOException {
        ParcelUuid uuid = new ParcelUuid(service);
        Object[][] candidates = {
            {adapter, device, 3, true, true, psm, uuid},
            {device, 3, true, true, psm, uuid},
            {device, 3, 1, true, true, psm, uuid},
            {3, 1, true, true, device, psm, uuid},
            {3, true, true, device, psm, uuid}
        };
        Throwable last = null;
        for (Object[] args : candidates) {
            try {
                Class<?>[] types = new Class<?>[args.length];
                for (int i = 0; i < args.length; i++) {
                    Object arg = args[i];
                    if (arg instanceof Integer) types[i] = int.class;
                    else if (arg instanceof Boolean) types[i] = boolean.class;
                    else types[i] = arg.getClass();
                }
                Constructor<BluetoothSocket> ctor = BluetoothSocket.class.getDeclaredConstructor(types);
                ctor.setAccessible(true);
                return ctor.newInstance(args);
            } catch (Throwable error) {
                last = error;
            }
        }
        throw new IOException("L2CAP BluetoothSocket constructor unavailable", last);
    }

    private void closeDirectSocket() {
        BluetoothSocket sock = directSocket;
        directSocket = null;
        directSettingsReady = false;
        closeQuietly(sock);
    }

    private static void closeQuietly(BluetoothSocket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {}
    }

    private boolean isDeviceConnected(BluetoothDevice device) {
        if (device == null) return linked;
        if (isConnectedMethod != null) {
            try {
                Object result = isConnectedMethod.invoke(device);
                if (result instanceof Boolean b) return b;
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        return linked;
    }

    private boolean isSmartRoutingEnabled() {
        return remotePrefs != null
            && remotePrefs.getBoolean(BluetoothAudioWire.VENDOR_SPOOF_PREFERENCE, false)
            && remotePrefs.getBoolean("smart_routing", false);
    }

    private boolean isInSmartRoutingStandby() {
        return isSmartRoutingEnabled()
            && (Boolean.FALSE.equals(audioConnected) || listener.isSmartRoutingStandby());
    }

    private boolean hasNonModeControls() {
        synchronized (stateLock) {
            for (Integer id : controls.keySet()) {
                if (id != ControlCommands.MODE && id != LOUD_SOUND_REDUCTION) return true;
            }
            return false;
        }
    }

    private boolean matchesBound(String candidate) {
        return candidate != null && !address.isEmpty() && address.equalsIgnoreCase(candidate);
    }

    private void restoreCachedMetadata() {
        synchronized (stateLock) {
            restoreCachedMetadataLocked();
        }
    }

    private void restoreCachedMetadataLocked() {
        if (address.isEmpty()) {
            model = "";
            name = "";
            firmware = "";
            return;
        }
        model = hostStorage.getString("model_" + address,
            remotePrefs != null ? remotePrefs.getString("model", "") : "");
        name = hostStorage.getString("name_" + address,
            remotePrefs != null ? remotePrefs.getString("name", "") : "");
        firmware = hostStorage.getString("firmware_" + address,
            remotePrefs != null ? remotePrefs.getString("firmware", "") : "");
    }

    private void persistMetadataLocked() {
        if (address.isEmpty()) return;
        SharedPreferences.Editor editor = hostStorage.edit();
        if (!model.isEmpty()) editor.putString("model_" + address, model);
        if (!name.isEmpty()) editor.putString("name_" + address, name);
        if (!firmware.isEmpty()) editor.putString("firmware_" + address, firmware);
        editor.apply();
    }

    private Map<Integer, List<Integer>> copyControlsAsListMapLocked() {
        Map<Integer, List<Integer>> copy = new LinkedHashMap<>();
        for (Map.Entry<Integer, int[]> entry : controls.entrySet()) {
            copy.put(entry.getKey(), toList(entry.getValue()));
        }
        return copy;
    }

    private static List<Integer> toList(int[] arr) {
        if (arr == null || arr.length == 0) return Collections.emptyList();
        List<Integer> list = new ArrayList<>(arr.length);
        for (int v : arr) list.add(v);
        return list;
    }

    private static int[] toArray(List<Integer> list) {
        if (list == null || list.isEmpty()) return new int[0];
        int[] arr = new int[list.size()];
        for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
        return arr;
    }

    private void close() {
        closed = true;
        synchronized (stateLock) { resetLoudSoundLocked(); }
        try {
            context.unregisterReceiver(btReceiver);
        } catch (RuntimeException ignored) {}
        closeDirectSocket();
        attBearer.stop();
        Thread rx = directReadThread;
        if (rx != null) rx.interrupt();
        ioThread.quitSafely();
    }
}
