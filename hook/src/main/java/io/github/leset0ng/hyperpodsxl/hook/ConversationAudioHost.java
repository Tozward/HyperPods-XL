package io.github.leset0ng.hyperpodsxl.hook;

import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.VolumeShaper;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Owns only its own bounded volume envelopes on the bound earbud's media players. */
final class ConversationAudioHost {
    private static final String TAG = "HyperPods-Conversation";
    private static final int CMD_START = 1, CMD_KEEPALIVE = 2, CMD_STOP = 3, CMD_QUERY = 4, CMD_UPDATE = 5;
    // Separate from framework duck/fade/mute IDs 1..4 and normal player-allocated IDs.
    private static final int SHAPER_ID = 0x48505843;
    private static final long MAX_SESSION_MS = 60_000, HEARTBEAT_MS = 1_500;
    private static final long SCAN_MS = 250, ATTACK_MS = 300, RELEASE_MS = 300;
    private static final float GAIN = 0.40f;
    private static volatile ConversationAudioHost installed;

    private final SharedPreferences preferences;
    private final Context context;
    private final HandlerThread thread;
    private volatile boolean closed;
    private volatile boolean cleanupComplete;
    private final AudioManager audio;
    private final Handler handler;
    private final int appUid;
    private final Api api;
    private final String unavailable;
    // All session and track state is confined to handler, including delayed cleanup.
    private final Map<Integer, Track> tracks = new LinkedHashMap<>();
    private IBinder owner;
    private IBinder.DeathRecipient death;
    private long session, generation, deadline, lastHeartbeat, lastCaptured, lastStartCaptured;
    private float targetGain = GAIN;
    private long rampMs = ATTACK_MS;
    private long releaseMs = RELEASE_MS;
    private String address = "";
    private String status;
    private Runnable watchdog;
    /** Set by the AudioManager callbacks; the 250ms scan skips the reflection walk when clean. */
    private volatile boolean playbackConfigsDirty;

    static ConversationAudioHost current() { return installed; }

    static synchronized void install(Context context, SharedPreferences preferences) throws Exception {
        if (installed != null) return;
        ConversationAudioHost host = new ConversationAudioHost(context, preferences);
        ReloadLifecycle.add(host::close);
        ReloadLifecycle.rejectWhile(host::busyForReload);
        installed = host;
        DiagnosticLog.i(TAG, host.unavailable == null ? "Conversation audio host ready" : host.unavailable);
    }

    private ConversationAudioHost(Context context, SharedPreferences preferences) throws Exception {
        this.preferences = preferences;
        this.context = context;
        status = HookStrings.get(context, R.string.hook_media_bridge_ready);
        audio = context.getSystemService(AudioManager.class);
        appUid = context.getPackageManager().getPackageUid(SpatialWire.APP, 0);
        Api resolved = null;
        String failure = null;
        try {
            if (audio == null || context.checkSelfPermission("android.permission.MODIFY_AUDIO_ROUTING")
                    != PackageManager.PERMISSION_GRANTED) {
                throw new IllegalStateException(HookStrings.get(context, R.string.hook_audio_route_permission_missing));
            }
            resolved = new Api();
        } catch (Exception | LinkageError error) {
            failure = HookStrings.get(context, R.string.hook_player_envelope_unavailable) + reason(error).getClass().getSimpleName();
            DiagnosticLog.w(TAG, failure, error);
        }
        api = resolved;
        unavailable = failure;
        thread = new HandlerThread("HyperPods-Conversation");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    void startLocal(String targetAddress, long requestedSession, IBinder token, Consumer<Bundle> callback) {
        startLocal(targetAddress, requestedSession, token, GAIN, ATTACK_MS, callback);
    }

    void startLocal(String targetAddress, long requestedSession, IBinder token,
            float initialGain, long initialRampMs, Consumer<Bundle> callback) {
        if (closed || !ReloadLifecycle.isActive()) {
            if (callback != null) callback.accept(result(false, HookStrings.get(context, R.string.hook_media_bridge_updated)));
            return;
        }
        Bundle request = new Bundle();
        request.putString("address", targetAddress);
        request.putLong("session", requestedSession);
        request.putLong("captured", SystemClock.elapsedRealtime());
        request.putFloat("gain", clampGain(initialGain));
        request.putLong("rampMs", clampRamp(initialRampMs, ATTACK_MS));
        request.putBinder("client", token);
        handler.post(() -> {
            Bundle reply;
            try { reply = execute(CMD_START, request); }
            catch (Exception | LinkageError error) {
                DiagnosticLog.w(TAG, "Local conversation start failed", reason(error));
                reply = result(false, HookStrings.get(context, R.string.hook_media_bridge_request_failed) + reason(error).getClass().getSimpleName());
            }
            if (callback != null) callback.accept(reply);
        });
    }

    void updateLocal(IBinder token, long requestedSession, float nextGain, long nextRampMs) {
        if (closed || !ReloadLifecycle.isActive()) return;
        Bundle request = new Bundle();
        request.putLong("session", requestedSession);
        request.putLong("captured", SystemClock.elapsedRealtime());
        request.putFloat("gain", clampGain(nextGain));
        request.putLong("rampMs", clampRamp(nextRampMs, ATTACK_MS));
        request.putBinder("client", token);
        handler.post(() -> {
            try { execute(CMD_UPDATE, request); }
            catch (Exception | LinkageError ignored) {}
        });
    }

    void keepaliveLocal(IBinder token, long requestedSession) {
        if (closed || !ReloadLifecycle.isActive()) return;
        Bundle request = new Bundle();
        request.putLong("session", requestedSession);
        request.putLong("captured", SystemClock.elapsedRealtime());
        request.putBinder("client", token);
        handler.post(() -> {
            try { execute(CMD_KEEPALIVE, request); }
            catch (Exception | LinkageError ignored) {}
        });
    }

    void stopLocal(IBinder token, long requestedSession, Consumer<Bundle> callback) {
        stopLocal(token, requestedSession, RELEASE_MS, callback);
    }

    void stopLocal(IBinder token, long requestedSession, long nextReleaseMs, Consumer<Bundle> callback) {
        Bundle request = new Bundle();
        request.putLong("session", requestedSession);
        request.putLong("releaseMs", clampRamp(nextReleaseMs, RELEASE_MS));
        request.putBinder("client", token);
        handler.post(() -> {
            Bundle reply;
            try { reply = execute(CMD_STOP, request); }
            catch (Exception | LinkageError error) {
                reply = result(false, HookStrings.get(context, R.string.hook_media_bridge_request_failed) + reason(error).getClass().getSimpleName());
            }
            if (callback != null) callback.accept(reply);
        });
    }

    private static float clampGain(float gain) {
        if (Float.isNaN(gain)) return GAIN;
        return Math.max(0.05f, Math.min(1.0f, gain));
    }

    private static long clampRamp(long durationMs, long fallback) {
        if (durationMs <= 0) return fallback;
        return Math.min(durationMs, 10_000L);
    }

    private boolean active() { return owner != null; }

    private boolean pendingAudio() {
        if (active()) return true;
        long now = SystemClock.elapsedRealtime();
        for (Track track : tracks.values()) if (track.expiresAt > now) return true;
        return false;
    }

    private boolean busyForReload() {
        if (cleanupComplete) return false;
        AtomicBoolean busy = new AtomicBoolean(true);
        CountDownLatch done = new CountDownLatch(1);
        if (!handler.post(() -> {
            try { busy.set(pendingAudio()); }
            finally { done.countDown(); }
        })) return true;
        try { return !done.await(1_000, TimeUnit.MILLISECONDS) || busy.get(); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); return true; }
    }

    private void close() {
        if (cleanupComplete) return;
        // Gate incoming/queued Binder requests before draining the worker.
        closed = true;
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        if (!handler.post(() -> {
            try {
                // The preflight guard normally handles this. Refuse retirement if
                // a START raced that check; keep the worker alive to finish recovery.
                if (pendingAudio()) throw new IllegalStateException("Conversation audio became active during reload");
                if (owner != null && death != null) owner.unlinkToDeath(death, 0);
                owner = null; death = null; watchdog = null;
                tracks.clear();
                handler.removeCallbacksAndMessages(null);
            } catch (RuntimeException error) { failure.set(error); }
            finally { done.countDown(); }
        })) failure.set(new IllegalStateException("Conversation worker is unavailable"));
        try {
            if (failure.get() == null && !done.await(1_000, TimeUnit.MILLISECONDS))
                throw new IllegalStateException("Conversation worker cleanup timed out");
            if (failure.get() != null) throw failure.get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Conversation cleanup interrupted", error);
        } catch (RuntimeException error) {
            // A timed-out worker may still finish this cleanup. Keep old Binder
            // requests gated; the framework must not retire a failed generation.
            throw error;
        }
        thread.quitSafely();
        try { thread.join(1_000); }
        catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Conversation worker shutdown interrupted", error);
        }
        if (thread.isAlive()) throw new IllegalStateException("Conversation worker did not stop");
        if (installed == this) installed = null;
        cleanupComplete = true;
    }

    private boolean matches(IBinder token, long requestedSession) {
        return active() && owner.equals(token) && session == requestedSession;
    }

    private void checkAddress(String requested) {
        if (!BluetoothAdapter.checkBluetoothAddress(requested)
                || !requested.equalsIgnoreCase(preferences.getString("address", ""))) {
            throw new SecurityException(HookStrings.get(context, R.string.hook_bound_earbuds_only));
        }
    }

    private Bundle execute(int code, Bundle request) throws Exception {
        if (closed || !ReloadLifecycle.isActive()) return result(false, HookStrings.get(context, R.string.hook_media_bridge_updated));
        if (code == CMD_START && !ReloadLifecycle.canStartOperation())
            return result(false, HookStrings.get(context, R.string.hook_module_updating));
        IBinder token = request.getBinder("client");
        long requestedSession = request.getLong("session", 0);
        // Release must remain available after a route, binding, or permission change.
        if (code == CMD_STOP) {
            if (!active()) return stopResult(true, HookStrings.get(context, R.string.hook_session_ended));
            if (!matches(token, requestedSession)) return result(false, HookStrings.get(context, R.string.hook_old_stop_ignored));
            releaseMs = clampRamp(request.getLong("releaseMs", RELEASE_MS), RELEASE_MS);
            stop(HookStrings.get(context, R.string.hook_media_restore_submitted));
            return stopResult(true, status);
        }
        if (unavailable != null) return result(false, unavailable);
        if (code == CMD_QUERY) return result(true, status);
        if (code != CMD_START && code != CMD_KEEPALIVE && code != CMD_UPDATE) {
            return result(false, HookStrings.get(context, R.string.hook_unknown_bridge_command));
        }
        long now = SystemClock.elapsedRealtime();
        long captured = request.getLong("captured", -1);
        if (captured < 0 || now < captured || now - captured > 1_000) {
            return result(false, HookStrings.get(context, R.string.hook_expired_session_rejected));
        }
        if (token == null || requestedSession <= 0 || !token.isBinderAlive()) {
            return result(false, HookStrings.get(context, R.string.hook_valid_owner_missing));
        }
        if (code == CMD_KEEPALIVE) {
            if (!matches(token, requestedSession)) return result(false, HookStrings.get(context, R.string.hook_attenuation_session_ended));
            if (captured > lastCaptured) {
                lastCaptured = captured;
                lastHeartbeat = now;
            }
            playbackConfigsDirty = true;
            scan(generation);
            return result(active(), status);
        }
        if (code == CMD_UPDATE) {
            if (!matches(token, requestedSession)) return result(false, HookStrings.get(context, R.string.hook_attenuation_session_ended));
            if (captured > lastCaptured) {
                lastCaptured = captured;
                lastHeartbeat = now;
            }
            targetGain = clampGain(request.getFloat("gain", targetGain));
            rampMs = clampRamp(request.getLong("rampMs", rampMs), ATTACK_MS);
            // A gain update must reconcile immediately, not wait for the periodic safety scan.
            playbackConfigsDirty = true;
            scan(generation);
            return result(active(), status);
        }
        String requestedAddress = request.getString("address", "");
        checkAddress(requestedAddress);
        if (matches(token, requestedSession)) {
            // A repeated START is idempotent and never extends the absolute deadline.
            scan(generation);
            return result(active(), status);
        }
        if (captured <= lastStartCaptured) return result(false, HookStrings.get(context, R.string.hook_old_start_rejected));
        if (audio.getMode() != AudioManager.MODE_NORMAL) return result(false, HookStrings.get(context, R.string.hook_attenuation_paused_call));
        List<Candidate> candidates = candidates(requestedAddress);
        if (candidates.isEmpty()) return result(false, HookStrings.get(context, R.string.hook_no_controllable_tracks));
        stop(HookStrings.get(context, R.string.hook_previous_session_ended));
        generation++;
        long currentGeneration = generation;
        session = requestedSession;
        address = requestedAddress;
        owner = token;
        targetGain = clampGain(request.getFloat("gain", GAIN));
        rampMs = clampRamp(request.getLong("rampMs", ATTACK_MS), ATTACK_MS);
        releaseMs = RELEASE_MS;
        lastStartCaptured = lastCaptured = captured;
        lastHeartbeat = now;
        deadline = now + MAX_SESSION_MS;
        death = () -> handler.post(() -> {
            if (generation == currentGeneration && matches(token, requestedSession)) {
                stop(HookStrings.get(context, R.string.hook_client_exited_restore_submitted));
            }
        });
        try {
            token.linkToDeath(death, 0);
            playbackConfigsDirty = false;
            reconcile(candidates);
            if (submittedCount() == 0) throw new IllegalStateException(HookStrings.get(context, R.string.hook_no_envelope_tracks));
        } catch (Exception | LinkageError error) {
            stop(HookStrings.get(context, R.string.hook_envelope_failed_restore_requested));
            throw error;
        }
        status = HookStrings.get(context, R.string.hook_envelope_submitted);
        watchdog = new Runnable() {
            @Override public void run() {
                if (!active() || generation != currentGeneration) return;
                scan(currentGeneration);
                if (active() && generation == currentGeneration) handler.postDelayed(this, SCAN_MS);
            }
        };
        handler.postDelayed(watchdog, SCAN_MS);
        return result(true, status);
    }

    private long lastFullScan;

    private void scan(long expectedGeneration) {
        if (!active() || expectedGeneration != generation) return;
        long now = SystemClock.elapsedRealtime();
        try {
            checkAddress(address);
            if (now - lastHeartbeat > HEARTBEAT_MS || now >= deadline
                    || audio.getMode() != AudioManager.MODE_NORMAL || !owner.isBinderAlive()) {
                stop(HookStrings.get(context, R.string.hook_session_timeout_restore));
                return;
            }
            // The playback callback marks the list dirty. Between changes, a full reflection
            // walk every second is enough to notice a route loss; the 250ms tick only re-checks
            // the cheap invariants above unless something actually changed.
            boolean dirty = playbackConfigsDirty || now - lastFullScan >= 1_000L;
            if (!dirty) return;
            playbackConfigsDirty = false;
            lastFullScan = now;
            List<Candidate> current = candidates(address);
            if (current.isEmpty()) {
                stop(HookStrings.get(context, R.string.hook_route_lost_restore));
                return;
            }
            reconcile(current);
        } catch (Exception | LinkageError error) {
            DiagnosticLog.w(TAG, "Conversation player scan failed", reason(error));
            stop(HookStrings.get(context, R.string.hook_player_error_restore));
        }
    }

    private List<Candidate> candidates(String target) throws Exception {
        List<Candidate> result = new ArrayList<>();
        for (AudioPlaybackConfiguration config : audio.getActivePlaybackConfigurations()) {
            if (!(Boolean) api.isActive.invoke(config)
                    || config.getAudioAttributes().getUsage() != AudioAttributes.USAGE_MEDIA) continue;
            int type = (Integer) api.playerType.invoke(config);
            // Confirmed ROM types: AudioTrack=1, MediaPlayer=2. Others may silently ignore IPlayer.
            if (type != 1 && type != 2) continue;
            int uid = (Integer) api.clientUid.invoke(config);
            if (uid < 0 || uid == appUid || uid == android.os.Process.myUid()) continue;
            List<?> devices = (List<?>) api.devices.invoke(config);
            int[] deviceIds = (int[]) api.deviceIds.get(config);
            // getAudioDeviceInfos omits unresolved port IDs; do not treat a partial list as safe.
            if (devices.isEmpty() || deviceIds == null || devices.size() != deviceIds.length) continue;
            boolean allMatch = true;
            for (Object value : devices) {
                AudioDeviceInfo device = (AudioDeviceInfo) value;
                int devType = device.getType();
                if ((devType != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && devType != AudioDeviceInfo.TYPE_BLE_HEADSET)
                        || !target.equalsIgnoreCase(device.getAddress())) { allMatch = false; break; }
            }
            if (!allMatch) continue;
            Object proxy = api.playerProxy.invoke(config);
            if (proxy != null) result.add(new Candidate((Integer) api.playerId.invoke(config), uid, proxy));
        }
        return result;
    }

    private void reconcile(List<Candidate> candidates) throws Exception {
        Map<Integer, Candidate> selected = new LinkedHashMap<>();
        for (Candidate candidate : candidates) selected.put(candidate.id, candidate);
        for (Track track : new ArrayList<>(tracks.values())) {
            Candidate candidate = selected.get(track.id);
            if (!track.releasing && (candidate == null || candidate.uid != track.uid)) release(track);
        }
        for (Candidate candidate : selected.values()) {
            Track previous = tracks.get(candidate.id);
            if (previous != null && !previous.releasing && previous.generation == generation
                    && previous.uid == candidate.uid && Float.compare(previous.appliedGain, targetGain) == 0) continue;
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= RELEASE_MS + SCAN_MS) continue;
            float fromGain = (previous != null && !previous.releasing && previous.generation == generation)
                    ? previous.appliedGain : 1f;
            long effectiveRamp = Math.min(rampMs, Math.max(10L, remaining - RELEASE_MS - 50L));
            float t1 = Math.min(0.95f, Math.max(0.001f, (float) effectiveRamp / remaining));
            float t2 = Math.max(t1 + 0.001f, 1f - (float) RELEASE_MS / remaining);
            if (t2 >= 1f) continue;
            float[] curveTimes;
            float[] curveVolumes;
            if (t1 >= 0.006f) {
                curveTimes = new float[]{0f, t1 * 0.35f, t1 * 0.70f, t1, t2, 1f};
                curveVolumes = new float[]{
                        fromGain,
                        smoothLerp(fromGain, targetGain, 0.35f),
                        smoothLerp(fromGain, targetGain, 0.70f),
                        targetGain,
                        targetGain,
                        1f
                };
            } else {
                curveTimes = new float[]{0f, t1, t2, 1f};
                curveVolumes = new float[]{fromGain, targetGain, targetGain, 1f};
            }
            VolumeShaper.Configuration shape = api.envelope(remaining, curveTimes, curveVolumes);
            // JOIN rescales a non-monotonic 1 -> gain -> 1 curve and can deepen its duck.
            // A new session or stage update replaces that same ID without JOIN; recovery below is a monotonic JOIN.
            VolumeShaper.Operation operation = previous == null ? VolumeShaper.Operation.PLAY : api.replace(false);
            api.apply.invoke(candidate.proxy, shape, operation);
            // IPlayer is one-way. This records submission, not a confirmed acoustic result.
            tracks.put(candidate.id, new Track(candidate, generation, deadline, targetGain));
        }
    }

    private void stop(String message) {
        if (watchdog != null) handler.removeCallbacks(watchdog);
        watchdog = null;
        IBinder previousOwner = owner;
        IBinder.DeathRecipient previousDeath = death;
        owner = null;
        death = null;
        address = "";
        if (previousOwner != null && previousDeath != null) {
            try { previousOwner.unlinkToDeath(previousDeath, 0); }
            catch (RuntimeException ignored) { /* owner already died */ }
        }
        for (Track track : new ArrayList<>(tracks.values())) if (!track.releasing) release(track);
        status = message;
    }

    private void release(Track track) {
        if (track.releasing) return;
        track.releasing = true;
        long duration = releaseMs;
        try {
            // Joining starts from the current envelope gain and leaves player/stream volume intact.
            api.apply.invoke(track.proxy, api.envelope(duration,
                    new float[]{0f, 0.3f, 0.65f, 1f},
                    new float[]{
                            track.appliedGain,
                            smoothLerp(track.appliedGain, 1f, 0.3f),
                            smoothLerp(track.appliedGain, 1f, 0.65f),
                            1f
                    }),
                    api.replace());
        } catch (Exception | LinkageError error) {
            DiagnosticLog.w(TAG, "Release envelope submission failed; trying own-envelope termination", reason(error));
            terminate(track);
            return;
        }
        handler.postDelayed(() -> terminate(track), duration + 50);
    }

    private void terminate(Track track) {
        // An older release callback must never terminate a new session's shape on the same player.
        if (tracks.get(track.id) != track) return;
        try {
            api.apply.invoke(track.proxy, api.id.newInstance(SHAPER_ID), api.terminate());
            tracks.remove(track.id);
        } catch (Exception | LinkageError error) {
            if (!track.recoveryFailed) {
                DiagnosticLog.w(TAG, "Own-envelope cleanup unavailable; finite envelope ends at unity", reason(error));
            }
            track.recoveryFailed = true;
            status = HookStrings.get(context, R.string.hook_restore_unconfirmed_deadline);
            // Retain the proxy and retry only termination. Never resend an attenuation curve.
            handler.postDelayed(() -> {
                if (tracks.get(track.id) != track) return;
                if (SystemClock.elapsedRealtime() >= track.expiresAt) {
                    // Expiry is the independent fail-safe: the finite VolumeShaper envelope has
                    // already returned to unity, so drop the dead track rather than locking out future sessions.
                    tracks.remove(track.id);
                    if (!active()) status = HookStrings.get(context, R.string.hook_restore_deadline_reached);
                } else {
                    terminate(track);
                }
            }, 1_000);
        }
    }

    private static float smoothLerp(float start, float end, float u) {
        float eased = u * u * (3f - 2f * u);
        return start + (end - start) * eased;
    }

    private int submittedCount() {
        int count = 0;
        for (Track track : tracks.values()) if (!track.releasing && track.generation == generation) count++;
        return count;
    }

    private Bundle stopResult(boolean ok, String message) {
        Bundle out = result(ok, message);
        boolean confirmed = out.getBoolean("ok", false) && !active() && submittedCount() == 0;
        out.putBoolean("stopConfirmed", confirmed);
        return out;
    }

    private Bundle result(boolean ok, String message) {
        int failures = 0;
        for (Track track : tracks.values()) if (track.recoveryFailed) failures++;
        Bundle result = new Bundle();
        result.putBoolean("ok", ok && failures == 0);
        result.putBoolean("active", active());
        result.putInt("players", submittedCount());
        result.putString("status", failures == 0 ? message
                : HookStrings.get(context, R.string.hook_restore_unconfirmed_prefix) + failures + HookStrings.get(context, R.string.hook_restore_unconfirmed_tracks));
        result.putInt("recoveryFailures", failures);
        result.putLong("session", session);
        result.putLong("attackMs", rampMs);
        result.putLong("releaseMs", releaseMs);
        return result;
    }

    private static Throwable reason(Throwable error) {
        return error instanceof InvocationTargetException && error.getCause() != null ? error.getCause() : error;
    }

    private static class Candidate {
        final int id, uid;
        final Object proxy;
        Candidate(int id, int uid, Object proxy) { this.id = id; this.uid = uid; this.proxy = proxy; }
    }

    private static final class Track extends Candidate {
        final long generation;
        final long expiresAt;
        final float appliedGain;
        boolean releasing, recoveryFailed;
        Track(Candidate candidate, long generation, long expiresAt, float appliedGain) {
            super(candidate.id, candidate.uid, candidate.proxy);
            this.generation = generation;
            this.expiresAt = expiresAt;
            this.appliedGain = appliedGain;
        }
    }

    /** Resolve the ROM's hidden system APIs before publishing a usable capability. */
    private static final class Api {
        final Method playerId = AudioPlaybackConfiguration.class.getMethod("getPlayerInterfaceId");
        final Method isActive = AudioPlaybackConfiguration.class.getMethod("isActive");
        final Method playerType = AudioPlaybackConfiguration.class.getMethod("getPlayerType");
        final Method clientUid = AudioPlaybackConfiguration.class.getMethod("getClientUid");
        final Method devices = AudioPlaybackConfiguration.class.getMethod("getAudioDeviceInfos");
        final Method playerProxy = AudioPlaybackConfiguration.class.getMethod("getPlayerProxy");
        final Field deviceIds = AudioPlaybackConfiguration.class.getDeclaredField("mDeviceIds");
        final Method apply = Class.forName("android.media.PlayerProxy").getMethod("applyVolumeShaper",
                VolumeShaper.Configuration.class, VolumeShaper.Operation.class);
        final Method setId = VolumeShaper.Configuration.Builder.class.getMethod("setId", int.class);
        final Method options = VolumeShaper.Configuration.Builder.class.getMethod("setOptionFlags", int.class);
        final Constructor<VolumeShaper.Configuration> id = VolumeShaper.Configuration.class.getConstructor(int.class);
        final Class<?> operationBuilder = Class.forName("android.media.VolumeShaper$Operation$Builder");
        final Constructor<?> newOperation = operationBuilder.getConstructor();
        final Constructor<?> copyOperation = operationBuilder.getConstructor(VolumeShaper.Operation.class);
        final Method replace = operationBuilder.getMethod("replace", int.class, boolean.class);
        final Method terminate = operationBuilder.getMethod("terminate");
        final Method buildOperation = operationBuilder.getMethod("build");

        Api() throws Exception {
            deviceIds.setAccessible(true);
            envelope(1_000, new float[]{0f, 1f}, new float[]{GAIN, 1f});
            id.newInstance(SHAPER_ID);
            replace();
            terminate();
        }

        VolumeShaper.Configuration envelope(long duration, float[] times, float[] volumes) throws Exception {
            VolumeShaper.Configuration.Builder builder = new VolumeShaper.Configuration.Builder();
            setId.invoke(builder, SHAPER_ID);
            options.invoke(builder, 2); // OPTION_FLAG_CLOCK_TIME, confirmed in this ROM.
            return builder.setInterpolatorType(VolumeShaper.Configuration.INTERPOLATOR_TYPE_LINEAR)
                    .setDuration(duration).setCurve(times, volumes).build();
        }

        VolumeShaper.Operation replace() throws Exception {
            return replace(true);
        }

        VolumeShaper.Operation replace(boolean join) throws Exception {
            Object builder = copyOperation.newInstance(VolumeShaper.Operation.PLAY);
            replace.invoke(builder, SHAPER_ID, join);
            return (VolumeShaper.Operation) buildOperation.invoke(builder);
        }

        VolumeShaper.Operation terminate() throws Exception {
            Object builder = newOperation.newInstance();
            terminate.invoke(builder);
            return (VolumeShaper.Operation) buildOperation.invoke(builder);
        }
    }
}
