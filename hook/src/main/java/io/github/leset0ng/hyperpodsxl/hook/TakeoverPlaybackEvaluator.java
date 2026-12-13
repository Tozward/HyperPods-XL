package io.github.leset0ng.hyperpodsxl.hook;

import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import java.lang.reflect.Method;
import java.util.List;

/** Evaluates {@link AudioPlaybackConfiguration} lists for Smart Routing takeover eligibility. */
final class TakeoverPlaybackEvaluator {
    private final Method isActiveMethod;
    private final Method playerStateMethod;
    private final Method mutedByMethod;
    private final Method clientUidMethod;

    TakeoverPlaybackEvaluator() {
        isActiveMethod = optionalMethod("isActive");
        playerStateMethod = optionalMethod("getPlayerState");
        mutedByMethod = optionalMethod("getMutedBy");
        clientUidMethod = optionalMethod("getClientUid");
    }

    static int resolveSystemUiUid(Context context) {
        try {
            return context.getPackageManager().getPackageUid("com.android.systemui", 0);
        } catch (PackageManager.NameNotFoundException absent) {
            return -1;
        }
    }

    boolean hasTakeoverPlayback(List<AudioPlaybackConfiguration> configs, AudioManager manager, int systemUiUid) {
        return evaluatePlaybackScore(configs, manager, systemUiUid) >= BluetoothAudioWire.SCORE_HIJACK_MIN;
    }

    int evaluatePlaybackScore(List<AudioPlaybackConfiguration> configs, AudioManager manager, int systemUiUid) {
        int best = manager != null
            ? BluetoothAudioWire.audioScoreForMode(manager.getMode())
            : BluetoothAudioWire.SCORE_IDLE;
        if (configs == null || configs.isEmpty()) return best;
        Boolean cachedMusicActive = null;
        for (AudioPlaybackConfiguration config : configs) {
            if (config == null) continue;
            AudioAttributes attrs = config.getAudioAttributes();
            if (attrs == null) continue;
            int usage = attrs.getUsage();
            if (BluetoothAudioWire.audioScoreForUsage(usage) < BluetoothAudioWire.SCORE_HIJACK_MIN) continue;

            int clientUid = invokeInt(clientUidMethod, config, -1);
            boolean active;
            if (isActiveMethod != null) {
                active = invokeBoolean(isActiveMethod, config);
            } else {
                if (cachedMusicActive == null) cachedMusicActive = manager != null && manager.isMusicActive();
                active = cachedMusicActive;
            }
            int playerState = invokeInt(playerStateMethod, config, -1);
            int mutedBy = invokeInt(mutedByMethod, config, -1);
            if (!active && playerState == BluetoothAudioWire.PLAYER_STATE_STARTED && mutedBy < 0 && cachedMusicActive == null) {
                cachedMusicActive = manager != null && manager.isMusicActive();
            }
            boolean musicActive = Boolean.TRUE.equals(cachedMusicActive);
            int score = BluetoothAudioWire.playbackAudioScore(
                active, playerState, mutedBy, clientUid, systemUiUid, usage, musicActive);
            if (score > best) best = score;
        }
        return best;
    }

    private static Method optionalMethod(String name) {
        try {
            return AudioPlaybackConfiguration.class.getMethod(name);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static boolean invokeBoolean(Method method, Object target) {
        if (method == null) return false;
        try {
            return Boolean.TRUE.equals(method.invoke(target));
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return false;
        }
    }

    private static int invokeInt(Method method, Object target, int fallback) {
        if (method == null) return fallback;
        try {
            Object value = method.invoke(target);
            return value instanceof Integer number ? number : fallback;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return fallback;
        }
    }
}
