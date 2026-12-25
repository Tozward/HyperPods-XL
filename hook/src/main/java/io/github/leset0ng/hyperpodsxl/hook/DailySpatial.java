package io.github.leset0ng.hyperpodsxl.hook;

import android.content.SharedPreferences;
import android.media.AudioManager;
import android.media.Spatializer;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import java.util.List;

/** One scoped Bluetooth host per process, like BluetoothAudioNative. Never owns a global toggle. */
final class DailySpatial {
    private static final String TAG = "XL-Route22";
    private static final String OWNER = "xl_system_spatial_owned:";
    private static SystemPoseBridge bridge;
    private static SharedPreferences prefs;
    private static AudioManager audio;
    private static String address = "";
    private static boolean systemActive, enabled, dirty;
    private static long target;

    private static Boolean supported;
    static synchronized boolean supportsRoute() {
        if (supported==null) supported=supported();
        return supported;
    }
    private static boolean supported() {
        if (!"Xiaomi".equalsIgnoreCase(Build.MANUFACTURER) || Build.VERSION.SDK_INT != 37) return false;
        try {
            // The vendor property can be private. In that case require a Dolby HAL plus
            // the exact two-byte mode signature (checked by SystemPoseBridge before SET).
            String vendor = (String) Class.forName("android.os.SystemProperties")
                .getMethod("get",String.class).invoke(null,"persist.vendor.audio.effectimplenter");
            if (!vendor.isEmpty()) return "dolby".equals(vendor);
            return "DAP_Spatializer / Dolby Laboratories".equals(DolbyHidl.inspect());
        } catch (Exception | LinkageError e) { return false; }
    }
    private static final class Device {
        final Object service, device;
        final Class<?> api, attr;
        final String mac;
        Device(String mac) throws ReflectiveOperationException {
            this.mac = mac;
            api = Class.forName("android.media.IAudioService");
            attr = Class.forName("android.media.AudioDeviceAttributes");
            Object token = Class.forName("android.os.ServiceManager").getMethod("getService",String.class)
                .invoke(null,"audio");
            service = Class.forName("android.media.IAudioService$Stub")
                .getMethod("asInterface",IBinder.class).invoke(null,token);
            device = attr.getConstructor(int.class,int.class,String.class).newInstance(2,8,mac);
        }
        boolean read() throws ReflectiveOperationException {
            List<?> list = (List<?>)api.getMethod("getSpatializerCompatibleAudioDevices").invoke(service);
            for (Object entry : list)
                if ((int)attr.getMethod("getType").invoke(entry)==8 &&
                        mac.equalsIgnoreCase((String)attr.getMethod("getAddress").invoke(entry))) return true;
            return false;
        }
        boolean write(boolean value) throws ReflectiveOperationException {
            api.getMethod(value ? "addSpatializerCompatibleAudioDevice" :
                "removeSpatializerCompatibleAudioDevice",attr).invoke(service,device);
            boolean ok = read()==value;
            Log.w(TAG,"device preference="+value+" verified="+ok);
            return ok;
        }
    }

    // The per-device Android preference is authoritative on attach and on changes.
    // An old XL snapshot is never permission to change a system setting.
    static boolean matches(boolean connected, boolean normal, boolean bound) {
        return connected && normal && bound;
    }
    static synchronized boolean attach(AudioManager manager, Spatializer system, SharedPreferences store,
                                        String mac, boolean saved, boolean first, boolean playing) {
        if (bridge!=null && !first && !dirty) return saved;
        if (system==null) return saved;
        audio=manager;
        address=mac;
        prefs=store;
        if (bridge==null) {
            bridge=new SystemPoseBridge(system,manager);
            bridge.playback(playing);
        }
        route();
        try {
            boolean current=new Device(mac).read();
            String key=BluetoothAudioWire.FIXED_PREFERENCE+":"+mac;
            if (!current && store.contains(OWNER+mac)) store.edit().remove(OWNER+mac).apply();
            if (saved!=current || !store.contains(key)) store.edit().putBoolean(key,current).apply();
            dirty=false;
            Log.w(TAG,"bound preference="+current+" previous="+saved+" playing="+playing);
            return current;
        } catch (Exception | LinkageError error) {
            dirty=true;
            failure(error);
            return saved;
        }
    }
    static synchronized void playback(boolean playing) {
        if (bridge!=null) bridge.playback(playing);
    }
    static synchronized boolean select(String mac, boolean value) {
        if (bridge==null || audio==null) return false;
        try {
            if (!matches(address.equalsIgnoreCase(mac),audio.getMode()==AudioManager.MODE_NORMAL,
                    SpatialOutputPreference.isBoundMediaOutput(audio,mac))) return false;
            dirty=true;
            Device d=new Device(mac);
            boolean current=d.read();
            if (value!=current && !d.write(value)) return false;
            if (!value) prefs.edit().remove(OWNER+mac).apply();
            else if (!current) prefs.edit().putBoolean(OWNER+mac,true).apply();
            return true;
        } catch (Exception | LinkageError error) {
            failure(error);
            return false;
        }
    }
    private static void failure(Throwable e) {
        Log.w(TAG,"preference unavailable "+e.getClass().getSimpleName());
    }
    static synchronized void closeTarget(long next) { changeTarget(next,false); }
    static synchronized void setTarget(long next) { changeTarget(next,true); }
    private static void changeTarget(long next, boolean unbind) {
        if (target!=next) {
            if (bridge!=null) {
                bridge.close();
                bridge=null;
                if (unbind && prefs.getBoolean(OWNER+address,false)) {
                    try {
                        Device old=new Device(address);
                        if (!old.read() || old.write(false)) prefs.edit().remove(OWNER+address).apply();
                    } catch (Exception | LinkageError e) { failure(e); }
                }
            }
            address="";
            dirty=systemActive=enabled=false;
            prefs=null;
            audio=null;
            target=next;
        }
        BluetoothAudioNative.setTarget(next);
    }
    private static void route() {
        if (bridge!=null) bridge.route(address,systemActive && enabled);
    }
    static synchronized void setSystemSpatializer(boolean active) {
        BluetoothAudioNative.setSystemSpatializer(active);
        if (active!=systemActive) dirty=true;
        systemActive=active;
        route();
    }
    static synchronized void setEnabled(boolean on) {
        BluetoothAudioNative.setEnabled(on);
        if (!on && enabled) dirty=true;
        enabled=on;
        route();
    }
    static synchronized void startPose() {
        if (bridge!=null && enabled && systemActive) bridge.startSession();
    }
    static synchronized void resetPose() {
        BluetoothAudioNative.resetPose();
        if (bridge!=null) bridge.reset();
    }
    static synchronized void setPose(float x,float y,float z,long captured) {
        if (systemActive && bridge!=null) {
            if (enabled) bridge.send(x,y,z,captured);
        } else BluetoothAudioNative.setPose(x,y,z,captured);
    }
    static synchronized int status() {
        int value=BluetoothAudioNative.status();
        if (!systemActive || bridge==null) return value;
        return (value & ~BluetoothAudioNative.TRACKING) |
            (enabled && bridge.tracking() ? BluetoothAudioNative.TRACKING : 0);
    }
}
