package io.github.leset0ng.hyperpodsxl.hook;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import io.github.leset0ng.hyperpodsxl.protocol.LidSession;

/**
 * Follows the case lid from verified proximity advertisements. Relayed advertisements arrive tens
 * of milliseconds apart and closes are no longer missed, so every observed reopen is real and a
 * short settle still rides out a wobbling lid. Main thread only.
 */
final class LidController {
    interface Actions {
        /** A real open, not the first state heard after the screen came on. */
        void opened();
        /** First state heard after screen-on was already open; skip popup, allow idle auto-connect. */
        default void baselineOpen() {}
        /** The lid stayed open through the settle. */
        void confirmed();
        /** [repeat] is true for the follow-up closes of one closing. */
        void closed(boolean changed, boolean repeat);
    }

    /** The first state heard this soon after the screen came on was not seen opening. */
    private static final long BASELINE_MS = 3000;
    /** A close can reach the dialog's process before the dialog listens for it; repeat it briefly. */
    private static final long[] CLOSE_REPEATS_MS = {700, 1500};

    private final Handler main = new Handler(Looper.getMainLooper());
    private final LidSession lid = new LidSession(3000, 300, 15000);
    private final Actions actions;
    private final Object closeToken = new Object();
    private Boolean open;
    private boolean pendingBaseline;
    /** A host that starts with the lid already open did not see it opening either. */
    private long screenOnAt = SystemClock.elapsedRealtime();
    // Wait for the short settle window before launching the popup so wobbling lids and
    // transient samples never fire duplicate or false popups.
    private final Runnable confirm;

    LidController(Actions actions) {
        this.actions = actions;
        confirm = () -> {
            if (!lid.confirm(SystemClock.elapsedRealtime())) return;
            if (pendingBaseline) {
                pendingBaseline = false;
                actions.baselineOpen();
            } else {
                actions.opened();
                actions.confirmed();
            }
        };
    }

    /** Null until a state is heard this screen session. */
    Boolean open() { return open; }

    /** The lid may move unseen with the screen off; forget it so the next open is a fresh transition. */
    void screen(boolean on) {
        if (on) { screenOnAt = SystemClock.elapsedRealtime(); return; }
        main.removeCallbacks(confirm);
        main.removeCallbacksAndMessages(closeToken);
        pendingBaseline = false;
        lid.reset();
        open = null;
    }

    void close() {
        main.removeCallbacksAndMessages(null);
    }

    /** Returns whether the sample was new enough to update the readings. */
    boolean observe(boolean lidOpen, long capturedAt, String source) {
        long now = SystemClock.elapsedRealtime();
        boolean creditDelivery = "shennong".equals(android.os.Build.DEVICE);
        if (!lid.observe(lidOpen, capturedAt, now, creditDelivery)) return false;
        Boolean previous = open;
        boolean changed = previous == null || previous != lidOpen;
        boolean baseline = previous == null && now - screenOnAt < BASELINE_MS;
        if (changed) DiagnosticLog.i("HyperPods-XL", "Hub lid " + (lidOpen ? "open" : "closed") + " · " + (now - capturedAt) + " ms · " + source);
        open = lidOpen;
        if (!lidOpen) {
            pendingBaseline = false;
            actions.closed(changed, false);
            if (changed) for (long delay : CLOSE_REPEATS_MS) main.postAtTime(() -> {
                if (Boolean.FALSE.equals(open)) actions.closed(true, true);
            }, closeToken, SystemClock.uptimeMillis() + delay);
        }
        main.removeCallbacks(confirm);
        Long settle = lid.confirmationDelay(now);
        if (lidOpen && changed) {
            main.removeCallbacksAndMessages(closeToken);
            pendingBaseline = baseline;
            if (creditDelivery && settle != null) DiagnosticLog.i("HyperPods-XL",
                "Lid timing deliveryMs=" + (now - capturedAt) + " settleMs=" + settle + " baseline=" + baseline);
        }
        if (settle != null) main.postDelayed(confirm, settle);
        return true;
    }
}
