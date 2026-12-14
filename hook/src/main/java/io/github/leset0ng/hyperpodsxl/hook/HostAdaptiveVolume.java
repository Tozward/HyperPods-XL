package io.github.leset0ng.hyperpodsxl.hook;

import android.content.Intent;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import io.github.leset0ng.hyperpodsxl.protocol.AdaptiveVolumePolicy;
import io.github.leset0ng.hyperpodsxl.protocol.Event;
import io.github.leset0ng.hyperpodsxl.protocol.SmartRoutingCodec;

/** One instance per live AACP channel. All policy and Binder work runs on its I/O handler. */
final class HostAdaptiveVolume {
    static final String CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    static final int PERSONALIZED = 0x26;
    private static final int STREAM_ASSISTANT = 11;
    private static final String TAG = "HyperPods-Audio";
    private final HostControlSession session;
    private final String address;
    private final Handler io;
    private final AudioManager audio;
    private final SpatialBridgeClient bridge;
    private final AdaptiveVolumePolicy policy = new AdaptiveVolumePolicy();
    private final Runnable retry = this::apply;
    private long received;

    HostAdaptiveVolume(HostControlSession session, String address, Handler io, AudioManager audio,
            SpatialBridgeClient bridge) {
        this.session = session;
        this.address = address;
        this.io = io;
        this.audio = audio;
        this.bridge = bridge;
    }

    void beginClaim() {
        io.post(() -> {
            if (!session.isVolumeSession(this, address)) return;
            io.removeCallbacks(retry);
            policy.beginClaim();
            bridge.volumeOwnership(address, false);
        });
    }

    void confirmSource() {
        io.post(() -> {
            if (session.isVolumeSession(this, address) && policy.confirmSource()) {
                bridge.volumeOwnership(address, true);
                apply();
            }
        });
    }

    void event(Event event) {
        long now = SystemClock.elapsedRealtime();
        io.post(() -> {
            if (!session.isVolumeSession(this, address)) return;
            if (event instanceof Event.AdaptiveVolume targets) {
                received = now;
                policy.receive(targets, now);
            } else if (event instanceof Event.VolumeDrc drc) {
                policy.receiveDrc(drc);
                DiagnosticLog.i(TAG, "Volume DRC version=" + drc.getVersion() + " mode=" + drc.getMode());
                return;
            } else if (event instanceof Event.Control control && !control.getValue().isEmpty()) {
                int value = control.getValue().get(0);
                if (control.getId() == PERSONALIZED) {
                    policy.setEnabled(value == 1);
                } else if (control.getId() == SmartRoutingCodec.OWNS_CONNECTION_ID) {
                    if (policy.setOwned(value == 1)) bridge.volumeOwnership(address, value == 1);
                }
            }
            apply();
        });
    }

    private void apply() {
        io.removeCallbacks(retry);
        if (!session.isVolumeSession(this, address) || session.volumeSettingPending()) return;
        Event.AdaptiveVolume target = policy.pending(SystemClock.elapsedRealtime());
        if (target == null) return;
        Bundle result = bridge.applyVolume(address, target.getMedia(), target.getTelephony(), target.getVoice(), received);
        if (result.getBoolean("retry")) {
            io.postDelayed(retry, 100);
        } else if (result.getBoolean("ok")) {
            int category = result.getInt("category");
            int before = result.getInt("before");
            int after = result.getInt("after");
            int max = result.getInt("max");
            boolean accepted = result.getBoolean("accepted");
            policy.applied(category, before, after, SystemClock.elapsedRealtime(), accepted);
            if (accepted && before != after && max > 0) {
                byte[] rampEnd = policy.rampEnd(category, after, max, AdaptiveVolumePolicy.RAMP_END_ACHIEVED);
                if (rampEnd != null && session.isVolumeSession(this, address)) {
                    session.writeRawPacket(rampEnd);
                }
            }
        } else {
            policy.discardTarget();
        }
    }

    static boolean isCallOutput(AudioManager audio, String address) {
        int mode = audio.getMode();
        if (mode != AudioManager.MODE_IN_CALL && mode != AudioManager.MODE_IN_COMMUNICATION) return false;
        AudioDeviceInfo device = audio.getCommunicationDevice();
        return device != null && device.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            && address.equalsIgnoreCase(device.getAddress());
    }

    void changed(Intent intent) {
        if (!session.isVolumeSession(this, address) || session.volumeSettingPending()) return;
        int stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
        int before = intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1);
        int after = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1);
        try {
            int category;
            if (stream == AudioManager.STREAM_MUSIC && audio.getMode() == AudioManager.MODE_NORMAL
                    && SpatialOutputPreference.isBoundMediaOutput(audio, address)) {
                category = AdaptiveVolumePolicy.MEDIA;
            } else if (stream == STREAM_ASSISTANT && audio.getMode() == AudioManager.MODE_NORMAL
                    && SpatialOutputPreference.isBoundMediaOutput(audio, address)) {
                category = AdaptiveVolumePolicy.VOICE;
            } else if (stream == AudioManager.STREAM_VOICE_CALL && isCallOutput(audio, address)) {
                category = AdaptiveVolumePolicy.CALL;
            } else return;
            if (after != audio.getStreamVolume(stream) || audio.isStreamMute(stream)) return;
            byte[] packet = policy.localChange(category, before, after, audio.getStreamMaxVolume(stream),
                SystemClock.elapsedRealtime());
            if (packet != null && session.isVolumeSession(this, address)) {
                boolean sent = session.writeRawPacket(packet);
                DiagnosticLog.i(TAG, "Manual volume category=" + category + " index=" + before + "->" + after + " sent=" + sent);
            }
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Volume observation unavailable", error);
        }
    }
}
