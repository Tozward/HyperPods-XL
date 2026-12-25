package io.github.leset0ng.hyperpodsxl.hook;

import android.app.BroadcastOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import io.github.leset0ng.hyperpodsxl.protocol.AudioGateMode;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Direct host-to-host Binder client from {@code com.xiaomi.bluetooth} to {@link SpatialHost}
 * inside {@code com.android.bluetooth}. All transactions run synchronously on caller I/O threads
 * and never block the host main thread.
 */
final class SpatialBridgeClient {
    private static final String TAG = "HyperPods-XL";
    private static final long HANDSHAKE_TIMEOUT_MS = 1200L;

    interface Listener {
        void onSpatialHostReady();
        void onSpatialHostChanged();
        void onSpatialHostLost();
    }

    interface PlaybackListener {
        void onPlaybackChanged(boolean active, int audioScore);
    }

    private final Context context;
    private final IBinder clientToken = new Binder();
    private final Object lock = new Object();
    private final HandlerThread callbackThread;
    private final Handler callbackHandler;
    private volatile Listener listener;
    private volatile PlaybackListener playbackListener;
    private volatile boolean closed;
    private final java.util.concurrent.ExecutorService io = java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "hyperpods-playback-sync");
        thread.setDaemon(true);
        return thread;
    });
    private final java.util.concurrent.atomic.AtomicBoolean playbackSyncRunning =
        new java.util.concurrent.atomic.AtomicBoolean();
    private IBinder remote;
    private IBinder.DeathRecipient deathRecipient;

    private final BroadcastReceiver readyReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context receiverContext, Intent intent) {
            if (closed || !ReloadLifecycle.isActive() || intent == null) return;
            if (getSentFromUid() != Process.BLUETOOTH_UID) return;
            String action = intent.getAction();
            Listener current = listener;
            PlaybackListener playback = playbackListener;
            if (BluetoothAudioWire.READY.equals(action)) {
                clearRemote();
                if (current != null) callbackHandler.post(current::onSpatialHostReady);
                if (playback != null && intent.hasExtra(BluetoothAudioWire.EXTRA_PLAYBACK_ACTIVE)) {
                    boolean active = intent.getBooleanExtra(BluetoothAudioWire.EXTRA_PLAYBACK_ACTIVE, false);
                    int score = intent.getIntExtra(
                        BluetoothAudioWire.EXTRA_PLAYBACK_SCORE,
                        active ? BluetoothAudioWire.SCORE_MEDIA : BluetoothAudioWire.SCORE_IDLE);
                    callbackHandler.post(() -> playback.onPlaybackChanged(active, score));
                }
            } else if (BluetoothAudioWire.CHANGED.equals(action)) {
                if (current != null) callbackHandler.post(current::onSpatialHostChanged);
            } else if (BluetoothAudioWire.PLAYBACK_CHANGED.equals(action)) {
                if (playback != null) {
                    boolean active = intent.getBooleanExtra(BluetoothAudioWire.EXTRA_PLAYBACK_ACTIVE, false);
                    int score = intent.getIntExtra(
                        BluetoothAudioWire.EXTRA_PLAYBACK_SCORE,
                        active ? BluetoothAudioWire.SCORE_MEDIA : BluetoothAudioWire.SCORE_IDLE);
                    callbackHandler.post(() -> playback.onPlaybackChanged(active, score));
                }
            }
        }
    };

    private SpatialBridgeClient(Context context) {
        this.context = context.getApplicationContext();
        this.callbackThread = new HandlerThread("hyperpods-spatial-ipc");
        this.callbackThread.start();
        this.callbackHandler = new Handler(callbackThread.getLooper());
    }

    static SpatialBridgeClient install(Context context) {
        SpatialBridgeClient client = new SpatialBridgeClient(context);
        IntentFilter filter = new IntentFilter(BluetoothAudioWire.READY);
        filter.addAction(BluetoothAudioWire.CHANGED);
        filter.addAction(BluetoothAudioWire.PLAYBACK_CHANGED);
        client.context.registerReceiver(
            client.readyReceiver,
            filter,
            null,
            client.callbackHandler,
            Context.RECEIVER_EXPORTED
        );
        ReloadLifecycle.add(client::close);
        return client;
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    void setPlaybackListener(PlaybackListener listener) {
        this.playbackListener = listener;
    }

    void syncPlaybackState() {
        if (closed || !ReloadLifecycle.isActive()) return;
        // One query at a time; a burst of triggers collapses instead of spawning a thread each.
        if (!playbackSyncRunning.compareAndSet(false, true)) return;
        try {
            io.execute(() -> {
                try {
                    if (closed || !ReloadLifecycle.isActive()) return;
                    Bundle reply = request(SpatialWire.PLAYBACK_QUERY, "", Bundle.EMPTY);
                    if (closed || !ReloadLifecycle.isActive() || !reply.getBoolean("ok", false)) return;
                    PlaybackListener playback = playbackListener;
                    if (playback != null) {
                        boolean active = reply.getBoolean(BluetoothAudioWire.EXTRA_PLAYBACK_ACTIVE, false);
                        int score = reply.getInt(
                            BluetoothAudioWire.EXTRA_PLAYBACK_SCORE,
                            active ? BluetoothAudioWire.SCORE_MEDIA : BluetoothAudioWire.SCORE_IDLE);
                        callbackHandler.post(() -> playback.onPlaybackChanged(active, score));
                    }
                } finally {
                    playbackSyncRunning.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            playbackSyncRunning.set(false);
        }
    }

    Bundle query(String address) {
        return request(SpatialWire.QUERY, address, new Bundle());
    }

    Bundle setFixed(String address, boolean enabled) {
        Bundle extra = new Bundle();
        extra.putBoolean("enabled", enabled);
        return request(SpatialWire.FIXED, address, extra);
    }

    Bundle startTracking(String address) {
        return request(SpatialWire.START, address, new Bundle());
    }

    /** Returns whether the host accepted the pose; the fast path avoids Bundles entirely. */
    boolean sendPose(String address, long captured, long sequence, float[] vector) {
        if (closed || !ReloadLifecycle.isActive()) return false;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            DiagnosticLog.w(TAG, "Blocked SpatialBridgeClient IPC on main thread for op=POSE", null);
            return false;
        }
        synchronized (lock) {
            for (int attempt = 0; attempt < 2; attempt++) {
                IBinder binder = bindLocked();
                if (binder == null) return false;
                Parcel input = Parcel.obtain();
                Parcel output = Parcel.obtain();
                try {
                    input.writeInterfaceToken(SpatialWire.DESCRIPTOR);
                    input.writeString(address == null ? "" : address);
                    input.writeStrongBinder(clientToken);
                    input.writeLong(captured);
                    input.writeLong(sequence);
                    input.writeFloat(vector[0]);
                    input.writeFloat(vector[1]);
                    input.writeFloat(vector[2]);
                    if (!binder.transact(SpatialWire.POSE_FAST, input, output, 0)) {
                        clearRemoteLocked(binder);
                        return false;
                    }
                    output.readException();
                    return output.readBoolean();
                } catch (RemoteException | RuntimeException error) {
                    clearRemoteLocked(binder);
                    if (attempt == 0) continue;
                    return false;
                } finally {
                    input.recycle();
                    output.recycle();
                }
            }
            return false;
        }
    }

    Bundle stopTracking(String address) {
        return request(SpatialWire.STOP, address, new Bundle());
    }

    /** Sends STOP on an existing binder during generation retirement, off the main thread. */
    void stopTrackingOnShutdown(String address) {
        if (closed || address == null || address.isEmpty()) return;
        IBinder binder;
        synchronized (lock) {
            binder = remote;
        }
        if (binder == null || !binder.isBinderAlive()) return;
        Parcel input = Parcel.obtain();
        Parcel output = Parcel.obtain();
        try {
            input.writeInterfaceToken(SpatialWire.DESCRIPTOR);
            Bundle payload = new Bundle();
            payload.putString("address", address);
            payload.putBinder("client", clientToken);
            input.writeBundle(payload);
            if (binder.transact(SpatialWire.STOP, input, output, 0)) {
                output.readException();
            }
        } catch (RemoteException | RuntimeException ignored) {
        } finally {
            input.recycle();
            output.recycle();
        }
    }

    void peerIdle(String address, boolean idle) {
        Bundle extra = new Bundle();
        extra.putBoolean("idle", idle);
        request(SpatialWire.PEER_IDLE, address, extra);
    }

    boolean yieldMedia(String address) {
        Bundle extra = new Bundle();
        extra.putBoolean("connect", false);
        extra.putBoolean("keepHandsFree", true);
        return request(SpatialWire.AUDIO_ROUTE, address, extra).getBoolean("ok", false);
    }

    boolean setAudioRoute(String address, boolean connect) {
        return setAudioRoute(address, connect, false);
    }

    boolean setAudioRoute(String address, boolean connect, boolean autoMedia) {
        return requestAudioRoute(address, connect, autoMedia).getBoolean("ok", false);
    }

    Bundle requestAudioRoute(String address, boolean connect, boolean autoMedia) {
        if (address == null || address.isEmpty()) return failed("Missing device");
        Bundle extra = new Bundle();
        extra.putBoolean("connect", connect);
        extra.putBoolean("autoMedia", autoMedia);
        return request(SpatialWire.AUDIO_ROUTE, address, extra);
    }

    void volumeOwnership(String address, boolean owned) {
        Bundle extra = new Bundle();
        extra.putBoolean("owned", owned);
        request(SpatialWire.VOLUME, address, extra);
    }

    Bundle applyVolume(String address, int media, int call, int voice, long received) {
        Bundle extra = new Bundle();
        extra.putInt("media", media);
        extra.putInt("call", call);
        extra.putInt("voice", voice);
        extra.putLong("received", received);
        return request(SpatialWire.VOLUME, address, extra);
    }

    boolean setAudioGate(String address, AudioGateMode mode) {
        if (address == null || address.isEmpty() || mode == null) return false;
        Bundle extra = new Bundle();
        extra.putInt("mode", mode.getWireValue());
        return request(SpatialWire.AUDIO_GATE, address, extra).getBoolean("ok", false);
    }

    private Bundle request(int code, String address, Bundle extra) {
        if (closed || !ReloadLifecycle.isActive()) return failed("Client closed");
        if (Looper.myLooper() == Looper.getMainLooper()) {
            DiagnosticLog.w(TAG, "Blocked SpatialBridgeClient IPC on main thread for op=" + code, null);
            return failed("Main thread IPC forbidden");
        }
        synchronized (lock) {
            for (int attempt = 0; attempt < 2; attempt++) {
                IBinder binder = bindLocked();
                if (binder == null) return failed("SpatialHost not ready");
                Parcel input = Parcel.obtain();
                Parcel output = Parcel.obtain();
                try {
                    input.writeInterfaceToken(SpatialWire.DESCRIPTOR);
                    // Callers always hand over a fresh Bundle they do not read back.
                    Bundle payload = extra == null || extra == Bundle.EMPTY ? new Bundle() : extra;
                    payload.putString("address", address == null ? "" : address);
                    payload.putBinder("client", clientToken);
                    input.writeBundle(payload);
                    if (!binder.transact(code, input, output, 0)) {
                        clearRemoteLocked(binder);
                        return failed("Bridge version unsupported");
                    }
                    output.readException();
                    Bundle reply = output.readBundle(getClass().getClassLoader());
                    if (reply == null) return failed("Empty response");
                    if (reply.getBoolean("bridgeRetired", false)) {
                        clearRemoteLocked(binder);
                        if (attempt == 0) continue;
                    }
                    return reply;
                } catch (RemoteException | RuntimeException error) {
                    clearRemoteLocked(binder);
                    if (attempt == 0) continue;
                    return failed(error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName());
                } finally {
                    input.recycle();
                    output.recycle();
                }
            }
            return failed("SpatialHost reconnect failed");
        }
    }

    private IBinder bindLocked() {
        if (remote != null && remote.isBinderAlive()) return remote;
        clearRemoteLocked(remote);
        if (closed || !ReloadLifecycle.isActive()) return null;
        if (Looper.myLooper() == callbackThread.getLooper()) {
            DiagnosticLog.w(TAG, "Avoided re-entrant SpatialBridgeClient handshake on callback thread", null);
            return null;
        }

        AtomicReference<IBinder> discovered = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        Intent intent = new Intent(SpatialWire.ACTION)
            .setPackage(BluetoothAudioWire.HOST)
            .putExtra("created", SystemClock.elapsedRealtime())
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        Bundle options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
        context.sendOrderedBroadcast(
            intent,
            null,
            options,
            new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    if (getResultCode() == 1) {
                        Bundle extras = getResultExtras(false);
                        if (extras != null) {
                            discovered.set(extras.getBinder("bridge"));
                        }
                    }
                    latch.countDown();
                }
            },
            callbackHandler,
            0,
            null,
            null
        );
        try {
            if (!latch.await(HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return null;
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return null;
        }
        IBinder binder = discovered.get();
        if (binder == null || !binder.isBinderAlive()) return null;
        IBinder.DeathRecipient recipient = () -> {
            clearRemote();
            Listener current = listener;
            if (current != null && !closed) {
                callbackHandler.post(current::onSpatialHostLost);
            }
            PlaybackListener playback = playbackListener;
            if (playback != null && !closed) {
                callbackHandler.post(() -> playback.onPlaybackChanged(false, BluetoothAudioWire.SCORE_IDLE));
            }
        };
        try {
            binder.linkToDeath(recipient, 0);
        } catch (RemoteException error) {
            return null;
        }
        remote = binder;
        deathRecipient = recipient;
        return binder;
    }

    private void clearRemote() {
        synchronized (lock) {
            clearRemoteLocked(remote);
        }
    }

    private void clearRemoteLocked(IBinder expected) {
        if (remote == null || (expected != null && remote != expected)) return;
        if (deathRecipient != null) {
            try {
                remote.unlinkToDeath(deathRecipient, 0);
            } catch (RuntimeException ignored) {}
        }
        remote = null;
        deathRecipient = null;
    }

    private void close() {
        closed = true;
        listener = null;
        playbackListener = null;
        try {
            context.unregisterReceiver(readyReceiver);
        } catch (RuntimeException ignored) {}
        clearRemote();
        callbackThread.quitSafely();
        io.shutdownNow();
    }

    private static Bundle failed(String status) {
        Bundle bundle = new Bundle();
        bundle.putBoolean("ok", false);
        bundle.putString("status", status);
        return bundle;
    }
}
