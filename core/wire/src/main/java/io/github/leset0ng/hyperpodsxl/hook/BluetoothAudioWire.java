package io.github.leset0ng.hyperpodsxl.hook;

/** State shared by the A2DP host, app, and native controls. */
public final class BluetoothAudioWire {
    public static final String HOST = "com.android.bluetooth";
    public static final String READY = SpatialWire.APP + ".BLUETOOTH_AUDIO_READY";
    public static final String CHANGED = SpatialWire.APP + ".BLUETOOTH_AUDIO_CHANGED";
    public static final String PLAYBACK_CHANGED = SpatialWire.APP + ".BLUETOOTH_AUDIO_PLAYBACK";
    public static final String EXTRA_PLAYBACK_ACTIVE = "playbackActive";
    public static final String EXTRA_PLAYBACK_SCORE = "playbackScore";
    public static final String QUERY = "codec";
    public static final String FIXED_PREFERENCE = "dolby_fixed";
    public static final String VENDOR_SPOOF_PREFERENCE = "vendor_id_spoof";
    public static final String LEGACY_SPATIAL_CLEARED = "spatial_migrated";
    public static final String SET_FIXED = SpatialWire.ACTION + ".SET_FIXED";

    // Standard Apple Tipi audio priority scores mapped from Android AudioAttributes / AudioManager mode.
    public static final int SCORE_IDLE = 100;
    public static final int SCORE_HIJACK_MIN = 200;
    public static final int SCORE_NOTICE = 201;
    public static final int SCORE_MEDIA = 301;
    public static final int SCORE_RINGTONE = 401;
    public static final int SCORE_CALL = 501;
    public static final int SCORE_EMERGENCY = 601;

    public static final int PLAYER_STATE_STARTED = 2;
    public static final int MUTED_BY_MASTER = 1 << 0;
    public static final int MUTED_BY_STREAM_VOLUME = 1 << 1;
    public static final int MUTED_BY_STREAM_MUTED = 1 << 2;
    public static final int MUTED_BY_OP_PLAY_AUDIO = 1 << 3;
    public static final int MUTED_BY_CLIENT_VOLUME = 1 << 4;
    public static final int MUTED_BY_VOLUME_SHAPER = 1 << 5;
    public static final int MUTED_BY_PORT_VOLUME = 1 << 6;
    public static final int MUTED_BY_OP_CONTROL_AUDIO = 1 << 7;
    private static final int DISQUALIFYING_MUTE_MASK =
        MUTED_BY_OP_PLAY_AUDIO | MUTED_BY_CLIENT_VOLUME | MUTED_BY_VOLUME_SHAPER | MUTED_BY_OP_CONTROL_AUDIO;

    /**
     * Maps an Android {@code AudioAttributes.USAGE_*} value to its standard Apple Smart Routing
     * priority score (matching Apple's InterruptionPriorityForTipi.plist and Android audio tiers).
     */
    public static int audioScoreForUsage(int usage) {
        return switch (usage) {
            case 1000, // USAGE_EMERGENCY
                 1001  // USAGE_SAFETY
                -> SCORE_EMERGENCY;
            case 2,    // USAGE_VOICE_COMMUNICATION
                 3,    // USAGE_VOICE_COMMUNICATION_SIGNALLING
                 17    // USAGE_CALL_ASSISTANT
                -> SCORE_CALL;
            case 6     // USAGE_NOTIFICATION_RINGTONE
                -> SCORE_RINGTONE;
            case 1,    // USAGE_MEDIA
                 4,    // USAGE_ALARM
                 12,   // USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
                 14,   // USAGE_GAME
                 16    // USAGE_ASSISTANT
                -> SCORE_MEDIA;
            case 5,    // USAGE_NOTIFICATION
                 7,    // USAGE_NOTIFICATION_COMMUNICATION_REQUEST
                 8,    // USAGE_NOTIFICATION_COMMUNICATION_INSTANT
                 9,    // USAGE_NOTIFICATION_COMMUNICATION_DELAYED
                 10    // USAGE_NOTIFICATION_EVENT
                -> SCORE_NOTICE;
            default    // USAGE_UNKNOWN(0), ACCESSIBILITY(11), SONIFICATION(13), VIRTUAL_SOURCE(15)
                -> SCORE_IDLE;
        };
    }

    /** Maps an Android {@code AudioManager.MODE_*} value to its standard Smart Routing priority score. */
    public static int audioScoreForMode(int audioMode) {
        return switch (audioMode) {
            case 2, // MODE_IN_CALL
                 3, // MODE_IN_COMMUNICATION
                 4, // MODE_CALL_SCREENING
                 5, // MODE_CALL_REDIRECT
                 6  // MODE_COMMUNICATION_REDIRECT
                -> SCORE_CALL;
            case 1  // MODE_RINGTONE
                -> SCORE_RINGTONE;
            default // MODE_NORMAL(0)
                -> SCORE_IDLE;
        };
    }

    /**
     * Returns true for audio usages whose priority meets Apple's Hijack V2 threshold ({@code >= 200}).
     */
    public static boolean isTakeoverAudioUsage(int usage) {
        return audioScoreForUsage(usage) >= SCORE_HIJACK_MIN;
    }

    /** Returns true if a playback client UID belongs to system_server or SystemUI. */
    public static boolean isExcludedAudioClientUid(int uid, int systemUiUid) {
        if (uid < 0) return false;
        int appId = uid % 100_000;
        if (appId == 1000) return true; // Process.SYSTEM_UID
        return systemUiUid > 0 && appId == (systemUiUid % 100_000);
    }

    /**
     * Evaluates a playback configuration and returns its standard Smart Routing audio score
     * ({@link #SCORE_IDLE} when inactive, client-silenced, or excluded system UI noise).
     * Android 17 marks players muted by zero stream/port volume as {@code isActive() == false},
     * so started players muted only by output volume/mute still qualify unless silenced by client
     * volume, VolumeShaper, or AppOps.
     */
    public static int playbackAudioScore(
            boolean active,
            int playerState,
            int mutedBy,
            int clientUid,
            int systemUiUid,
            int usage,
            boolean musicActive) {
        int score = audioScoreForUsage(usage);
        if (score < SCORE_HIJACK_MIN) return SCORE_IDLE;
        if (score < SCORE_RINGTONE && isExcludedAudioClientUid(clientUid, systemUiUid)) {
            return SCORE_IDLE;
        }
        if (active) return score;
        if (playerState == PLAYER_STATE_STARTED) {
            boolean audible = mutedBy >= 0 ? (mutedBy & DISQUALIFYING_MUTE_MASK) == 0 : musicActive;
            return audible ? score : SCORE_IDLE;
        }
        return SCORE_IDLE;
    }

    /**
     * Evaluates whether a playback configuration should trigger Smart Routing takeover.
     */
    public static boolean isTakeoverPlaybackActive(
            boolean active,
            int playerState,
            int mutedBy,
            int clientUid,
            int systemUiUid,
            int usage,
            boolean musicActive) {
        return playbackAudioScore(active, playerState, mutedBy, clientUid, systemUiUid, usage, musicActive)
            >= SCORE_HIJACK_MIN;
    }

    private BluetoothAudioWire() {}
}
