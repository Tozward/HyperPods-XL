package io.github.leset0ng.hyperpodsxl.hook;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.util.Log;
import java.time.Instant;
import java.util.function.Consumer;

/** Captures only this module's records; never reads another app's logcat. */
public final class DiagnosticLog {
    public static final String ACTION = "io.github.leset0ng.hyperpodsxl.EXPORT_LOGS";
    public static final String PERMISSION = "io.github.leset0ng.hyperpodsxl.permission.DIAGNOSTICS";
    public static final int MAX_BYTES = 64 * 1024;
    private static final DiagnosticLogBuffer BUFFER = new DiagnosticLogBuffer(MAX_BYTES, 1000);
    private static final int PID = Process.myPid();
    private static volatile Consumer<String> sink;
    private static boolean installed;

    private DiagnosticLog() { }

    public static void setSink(Consumer<String> value) { sink = value; }
    public static String snapshot() { return BUFFER.snapshot(); }
    public static void i(String tag, String text) { write(Log.INFO, tag, text, null); }
    public static void w(String tag, String text) { write(Log.WARN, tag, text, null); }
    public static void w(String tag, String text, Throwable error) { write(Log.WARN, tag, text, error); }
    public static void e(String tag, String text, Throwable error) { write(Log.ERROR, tag, text, error); }

    public static void write(int priority, String tag, String text, Throwable error) {
        String detail = text + (error == null ? "" : "\n" + Log.getStackTraceString(error));
        // Redact and bound once; the buffer trusts records prepared here instead of repeating it.
        String clean = LogRedactor.limitUtf8(LogRedactor.redact(detail), 7500);
        // The record is already redacted and bounded; the buffer must not repeat that work.
        String record = BUFFER.add(Instant.now() + " " + priority + " [" + PID + ":"
                + Process.myTid() + "] " + tag + ": " + clean, true);
        Log.println(priority, tag, clean);
        Consumer<String> current = sink;
        if (current != null) {
            try { current.accept(record); }
            catch (RuntimeException ignored) { /* Diagnostics must not interrupt Bluetooth callbacks. */ }
        }
    }

    /** A host cannot load the app's anonymous ResultReceiver subclass. Send only its framework proxy. */
    public static Intent exportRequest(String host, ResultReceiver receiver) {
        Parcel parcel = Parcel.obtain();
        try {
            receiver.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            ResultReceiver proxy = ResultReceiver.CREATOR.createFromParcel(parcel);
            return new Intent(ACTION).setPackage(host).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                    .putExtra("created", SystemClock.elapsedRealtime()).putExtra("result", proxy);
        } finally {
            parcel.recycle();
        }
    }

    public static synchronized void install(Context context) {
        if (installed || !ReloadLifecycle.isActive()) return;
        Handler delivery = new Handler(Looper.getMainLooper());
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context host, Intent intent) {
                if (!ReloadLifecycle.isActive() || intent == null || !ACTION.equals(intent.getAction())) return;
                try {
                    // Even reading the timestamp can trigger lazy unparcelling of other extras.
                    long created = intent.getLongExtra("created", -1);
                    long age = SystemClock.elapsedRealtime() - created;
                    if (created < 0 || age < 0 || age > 3000) return;
                    ResultReceiver target = intent.getParcelableExtra("result", ResultReceiver.class);
                    if (target == null) return;
                    Bundle result = new Bundle();
                    result.putString("process", Application.getProcessName());
                    result.putString("log", snapshot());
                    target.send(1, result);
                } catch (RuntimeException ignored) {
                    // Incompatible or departed clients must never terminate the Bluetooth host.
                    Log.w("HyperPods-XL", "Skipping unavailable diagnostic log request");
                }
            }
        };
        context.registerReceiver(receiver, new IntentFilter(ACTION), PERMISSION, delivery, Context.RECEIVER_EXPORTED);
        ReloadLifecycle.add(() -> {
            context.unregisterReceiver(receiver);
            delivery.removeCallbacksAndMessages(null);
        });
        installed = true;
        i("HyperPods-XL", "Diagnostic log bridge ready in " + Application.getProcessName());
    }
}
