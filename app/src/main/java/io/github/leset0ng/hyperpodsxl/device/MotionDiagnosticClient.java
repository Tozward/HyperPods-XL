package io.github.leset0ng.hyperpodsxl.device;

import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;

import io.github.leset0ng.hyperpodsxl.hook.HubWire;
import org.json.JSONException;
import org.json.JSONObject;

/** Pull only while the existing background diagnostic writer/exporter is making a snapshot.
 * Never starts a host, opens a new connection or changes the hub's normal callback cadence.
 */
public final class MotionDiagnosticClient {
    private MotionDiagnosticClient() {}

    public static JSONObject fill(JSONObject spatial, IBinder binder, String address, boolean connected)
            throws JSONException {
        Bundle sample = null;
        long start = SystemClock.elapsedRealtime();
        if (connected && binder != null && address != null && !address.isEmpty()
                && Looper.myLooper() != Looper.getMainLooper()) {
            try {
                sample = pull(binder, address);
            } catch (RemoteException | RuntimeException ignored) {
                // Connection lost, module reloaded or a host without this optional transaction.
            }
        }
        return render(spatial, sample, connected, start, SystemClock.elapsedRealtime());
    }

    private static Bundle pull(IBinder binder, String address) throws RemoteException {
        Parcel input = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            Bundle payload = new Bundle();
            payload.putString("address", address);
            input.writeInterfaceToken(HubWire.DESCRIPTOR);
            input.writeBundle(payload);
            if (!binder.transact(HubWire.GET_MOTION_DIAGNOSTICS, input, reply, 0)) return null;
            reply.readException();
            if (reply.readInt() != HubWire.OK) return null;
            return reply.readBundle(MotionDiagnosticClient.class.getClassLoader());
        } finally {
            reply.recycle();
            input.recycle();
        }
    }

    static JSONObject render(JSONObject out, Bundle sample, boolean connected, long start, long now)
            throws JSONException {
        out.put("motionStatus", connected ? "unavailable" : "disconnected")
            .put("motionActive", JSONObject.NULL).put("packets", JSONObject.NULL)
            .put("poses", JSONObject.NULL).put("rate", JSONObject.NULL).put("vector", JSONObject.NULL)
            .put("motionSampleElapsedMs", JSONObject.NULL).put("motionPoseAgeMs", JSONObject.NULL);
        if (!connected || sample == null || sample.getInt("version") != 1) return out;
        long timestamp = sample.getLong("timestamp", -1);
        long age = sample.getLong("age", -1);
        long packets = sample.getLong("packets", -1);
        long poses = sample.getLong("poses", -1);
        String state = sample.getString("motionStatus", "");
        if (timestamp < start || timestamp > now || now - timestamp > 250
                || packets < 0 || poses < 0 || poses > packets
                || !sample.containsKey("motionActive") || !known(state)) return out;
        boolean active = sample.getBoolean("motionActive");
        if (active && (poses == 0 || age < 0 || age > 250)) return out;
        if (age >= 0) age += now - timestamp;
        if (active && age > 250) { active = false; state = "stale"; }
        int rate = sample.getInt("rate", -1);
        int magnitude = sample.getInt("magnitude", -1);
        out.put("motionSampleElapsedMs", timestamp)
            .put("motionPoseAgeMs", age >= 0 ? age : JSONObject.NULL)
            .put("motionStatus", state).put("motionActive", active)
            .put("packets", packets).put("poses", poses)
            .put("rate", active && rate >= 0 ? rate : JSONObject.NULL);
        if (active && "tracking".equals(state) && magnitude >= 0 && magnitude <= 360 && magnitude % 5 == 0)
            out.put("vector", "norm~" + magnitude + "deg");
        return out;
    }

    private static boolean known(String state) {
        return "idle".equals(state) || "starting".equals(state) || "waiting".equals(state)
            || "stopping".equals(state) || "tracking".equals(state) || "receiving".equals(state)
            || "calibrating".equals(state) || "stale".equals(state);
    }
}
