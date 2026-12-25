package io.github.leset0ng.hyperpodsxl.hook;

import android.os.ParcelFileDescriptor;
import android.util.Log;
import java.io.FileDescriptor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

/** Client for android.hardware.audio.effect@7.0 only. No vendor library is loaded. */
final class DolbyHidl {
    private static final String TAG = "HyperPods-Audio";
    private static final String BASE = "android.hardware.audio.effect@7.0::";
    private static final String FACTORY = BASE + "IEffectsFactory";
    private static final String EFFECT = BASE + "IEffect";
    private static final byte[] UUID = {9,-49,-44,-52,-99,-89,-62,70,-82,-102,6,-95,105,-115,108,-113};
    private static final int FRAMES = 480, BYTES = FRAMES * 2 * 4;
    private Object effect;
    private boolean enabled;
    private String step;
    private static final class Api {
        static final Class<?> BINDER = type("IHwBinder"), PARCEL = type("HwParcel"),
            BLOB = type("HwBlob"), HANDLE = type("NativeHandle");
        static final ConcurrentHashMap<String,Method> METHODS = new ConcurrentHashMap<>();
        private static Class<?> type(String name) {
            try { return Class.forName("android.os." + name); }
            catch (ClassNotFoundException ex) { throw new IllegalStateException(ex); }
        }
    }
    // Each method below uses one fixed overload. All reflection is on the control path.
    private static Object call(Object target, String name, Object... args) throws Exception {
        Class<?> type = target instanceof Class ? (Class<?>)target :
            Api.BINDER.isInstance(target) ? Api.BINDER : target.getClass();
        String key = type.getName() + "." + name;
        Method method = Api.METHODS.get(key);
        if (method == null) {
            Class<?>[] types = new Class<?>[args.length];
            for (int i=0; i<args.length; ++i) {
                Object a = args[i];
                types[i] = a == null ? Api.BINDER : a instanceof Long ? long.class :
                    a instanceof Integer ? int.class : a instanceof Short ? short.class :
                    a instanceof Byte ? byte.class : a instanceof Boolean ? boolean.class : a.getClass();
            }
            method = type.getMethod(name,types);
            Api.METHODS.put(key,method);
        }
        return method.invoke(target instanceof Class ? null : target,args);
    }
    private static Object blob(int size) throws Exception {
        return Api.BLOB.getConstructor(int.class).newInstance(size);
    }
    private static Object service() throws Exception {
        return call(Class.forName("android.os.HwBinder"),"getService",FACTORY,"default",false);
    }
    private static Object uuid() throws Exception {
        Object b=blob(16);
        call(b,"putInt8Array",0L,UUID);
        return b;
    }
    private static final class Tx implements AutoCloseable {
        final Object request,reply;
        Tx(String token) throws Exception {
            request = Api.PARCEL.getConstructor().newInstance();
            reply = Api.PARCEL.getConstructor().newInstance();
            call(request,"writeInterfaceToken",token);
        }
        void send(Object binder,int code) throws Exception {
            call(binder,"transact",code,request,reply,0);
            call(reply,"verifySuccess");
            int result = (int)call(reply,"readInt32");
            if (result != 0) throw new IllegalStateException("transaction=" + code + " result=" + result);
        }
        public void close() {
            try { call(request,"releaseTemporaryStorage"); call(request,"release"); }
            catch (Exception ignored) {}
            try { call(reply,"release"); } catch (Exception ignored) {}
        }
    }
    static String descriptor(Object factory) throws Exception {
        try (Tx t=new Tx(FACTORY)) {
            call(t.request,"writeBuffer",uuid());
            t.send(factory,2);
            Object b=call(t.reply,"readBuffer",72L);
            byte[] actual=new byte[16];
            call(b,"copyToInt8Array",16L,actual,16);
            if (!Arrays.equals(actual,UUID)) throw new IllegalStateException("unexpected implementation");
            String name=(String)call(b,"getString",40L);
            call(t.reply,"readEmbeddedBuffer",(long)name.getBytes("UTF-8").length+1,call(b,"handle"),40L,false);
            String vendor=(String)call(b,"getString",56L);
            call(t.reply,"readEmbeddedBuffer",(long)vendor.getBytes("UTF-8").length+1,call(b,"handle"),56L,false);
            return name+" / "+vendor;
        }
    }
    static String inspect() throws Exception { return descriptor(service()); }
    private void simple(int code) throws Exception {
        try (Tx t=new Tx(EFFECT)) { t.send(effect,code); }
    }
    private void create(Object f) throws Exception {
        try (Tx t=new Tx(FACTORY)) {
            call(t.request,"writeBuffer",uuid());
            for (int n=0;n<3;n++) call(t.request,"writeInt32",0);
            t.send(f,3);
            effect=call(t.reply,"readStrongBinder");
            if (effect==null) throw new IllegalStateException("null IEffect");
        }
    }
    private void configure() throws Exception {
        // HIDL 7 EffectBufferConfig: optional buffer 64, optional base 56, access 8.
        try (Tx t=new Tx(EFFECT)) {
            Object b=blob(256);
            call(b,"putInt8Array",0L,new byte[256]);
            for (long i : new long[]{0,128}) {
                call(b,"putInt8",i+64,(byte)1);
                call(b,"putString",i+72,"AUDIO_FORMAT_PCM_FLOAT");
                call(b,"putInt8",i+88,(byte)1);
                call(b,"putInt32",i+92,48000);
                call(b,"putInt8",i+96,(byte)1);
                call(b,"putString",i+104,"AUDIO_CHANNEL_OUT_STEREO");
                call(b,"putInt8",i+120,(byte)1);
                call(b,"putInt32",i+124,i==0 ? 1 : 0);
            }
            call(t.request,"writeBuffer",b);
            call(t.request,"writeStrongBinder",(Object)null);
            call(t.request,"writeStrongBinder",(Object)null);
            t.send(effect,2);
        }
    }
    private void device() throws Exception {
        try (Tx t=new Tx(EFFECT)) {
            Object b=blob(40);
            call(b,"putInt8Array",0L,new byte[40]);
            call(b,"putString",0L,"AUDIO_DEVICE_OUT_BLUETOOTH_A2DP");
            call(b,"putInt8",16L,(byte)1); // MAC union, effect only needs the device type.
            call(t.request,"writeBuffer",b);
            t.send(effect,6);
        }
    }
    private static ArrayList<Byte> vector(byte[] bytes) {
        ArrayList<Byte> v=new ArrayList<>(bytes.length);
        for(byte b:bytes) v.add(b);
        return v;
    }
    private void parameter(int key,byte[] value) throws Exception {
        try (Tx t=new Tx(EFFECT)) {
            call(t.request,"writeInt8Vector",vector(new byte[]{(byte)key,0,0,0}));
            call(t.request,"writeInt8Vector",vector(value));
            t.send(effect,23);
        }
    }
    boolean pose(float x,float y,float z) {
        try {
            ByteBuffer b=ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
            b.position(12);
            // XL MotionCalibration maps a right turn to positive yaw. This Dolby
            // implementation expects positive yaw for left. For Rz(yaw)*Rx(pitch)
            // negating yaw flips both sy*sp and sy*cp, leaving cy*sp unchanged.
            parameter(6,b.putFloat(x).putFloat(-y).putFloat(-z).array());
            return true;
        } catch(Exception e) { return false; }
    }
    private static Object buffer(ParcelFileDescriptor fd) throws Exception {
        Object b=blob(56);
        call(b,"putInt8Array",0L,new byte[56]);
        call(b,"putInt64",0L,NEXT.getAndIncrement());
        call(b,"putInt32",8L,FRAMES);
        Object h=Api.HANDLE.getConstructor(FileDescriptor.class,boolean.class)
            .newInstance(fd.getFileDescriptor(),false);
        call(b,"putNativeHandle",16L,h);
        call(b,"putInt64",32L,(long)BYTES);
        call(b,"putString",40L,"ashmem");
        return b;
    }
    private static final java.util.concurrent.atomic.AtomicLong NEXT =
        new java.util.concurrent.atomic.AtomicLong(android.os.SystemClock.elapsedRealtimeNanos());
    private void buffers(int in,int out) throws Exception {
        try (ParcelFileDescriptor i=ParcelFileDescriptor.fromFd(in);
             ParcelFileDescriptor o=ParcelFileDescriptor.fromFd(out); Tx t=new Tx(EFFECT)) {
            call(t.request,"writeBuffer",buffer(i));
            call(t.request,"writeBuffer",buffer(o));
            t.send(effect,21);
        }
    }
    private int[] queue() throws Exception {
        try (Tx t=new Tx(EFFECT)) {
            t.send(effect,20);
            Object b=call(t.reply,"readBuffer",32L);
            long parent=(long)call(b,"handle");
            int count=(int)call(b,"getInt32",8L), quantum=(int)call(b,"getInt32",24L);
            int flavor=(int)call(b,"getInt32",28L);
            if(count!=4 || quantum!=4 || flavor!=1)
                throw new IllegalStateException("FMQ "+count+"/"+quantum+"/"+flavor);
            Object grants=call(t.reply,"readEmbeddedBuffer",96L,parent,0L,true);
            Object handle=call(t.reply,"readEmbeddedNativeHandle",parent,16L);
            int[] meta=new int[9];
            for(int n=0;n<4;n++) {
                long off=24L*n;
                int index=(int)call(grants,"getInt32",off+4);
                int at=(int)call(grants,"getInt32",off+8);
                long length=(long)call(grants,"getInt64",off+16);
                if(index!=0 || at<0 || length<=0 || at+length>65536 || length>65536)
                    throw new IllegalStateException("unexpected FMQ grant");
                meta[1+2*n]=at;
                meta[2+2*n]=(int)length;
            }
            FileDescriptor fd=(FileDescriptor)call(handle,"getFileDescriptor");
            meta[0]=ParcelFileDescriptor.dup(fd).detachFd();
            return meta;
        }
    }
    // Mirror EffectHalHidl: the remote effect itself identifies its worker.
    // No process scans, root, global properties or priority changes to Binder threads.
    private void requestWorkerPriority(long preparedAt) {
        if (android.os.Process.myUid() != 1002) return; // system Bluetooth only
        String at = "property";
        int workerPid = 0, workerTid = 0;
        try {
            int policy=(int)Class.forName("android.os.SystemProperties")
                .getMethod("getInt",String.class,int.class).invoke(null,"audio.spatializer.priority",1);
            if (policy < 1 || policy > 3) {
                Log.w(TAG,"stage=hidl event=priority disabledByPolicy=1");
                return;
            }
            at="getDebugInfo";
            int pid;
            try (Tx t=new Tx("android.hidl.base@1.0::IBase")) {
                call(effect,"transact",257049926,t.request,t.reply,0);
                call(t.reply,"verifySuccess");
                pid=(int)call(call(t.reply,"readBuffer",24L),"getInt32",0L);
            }
            at="gtid";
            int tid;
            try (Tx t=new Tx(EFFECT)) {
                call(t.request,"writeInt32",0x67746964); // 'gtid'
                call(t.request,"writeInt8Vector",vector(new byte[0]));
                call(t.request,"writeInt32",4);
                t.send(effect,22);
                Object raw=call(t.reply,"readInt8Vector");
                if (!(raw instanceof ArrayList<?> bytes) || bytes.size()!=4)
                    throw new IllegalStateException("worker id size");
                tid=0;
                for(int i=0;i<4;i++) tid |= ((Byte)bytes.get(i)&255) << (8*i);
            }
            if(pid<=1 || tid<=1 || tid==pid || pid==android.os.Process.myPid())
                throw new IllegalStateException("invalid effect worker");
            workerPid = pid;
            workerTid = tid;
            at="scheduling_policy";
            Object binder=Class.forName("android.os.ServiceManager")
                    .getMethod("checkService",String.class).invoke(null,"scheduling_policy");
            if(binder==null) throw new IllegalStateException("no scheduling service");
            Class<?> api=Class.forName("android.os.ISchedulingPolicyService");
            Object svc=Class.forName(api.getName()+"$Stub")
                .getMethod("asInterface",android.os.IBinder.class).invoke(null,binder);
            at="requestPriority";
            int result=(int)api.getMethod("requestPriority",int.class,int.class,int.class,boolean.class)
                .invoke(svc,pid,tid,1,false);
            Log.w(TAG,"stage=hidl event=priority pid="+pid+" tid="+tid+" requested=1 result="+result);
            if (result == 0) return;
        } catch(Exception | LinkageError e) {
            Log.w(TAG,"stage=hidl event=priority unavailable="+at+" reason="+e.getClass().getSimpleName());
        }
        // Only the verified, newly created effect publishes its own gtid. The
        // optional owner-started diagnostic listener rechecks these values.
        // Never wait for it, execute commands, or accept priority requests here.
        if (workerTid > 0 && "shennong".equals(android.os.Build.DEVICE)) {
            Log.w(TAG, "stage=hidl event=worker7 " + workerPid + " " + workerTid + " "
                + preparedAt + " " + android.os.SystemClock.elapsedRealtime());
        }
    }
    int[] open(int input,int output) throws Exception {
        step="factory";
        Object factory=service();
        step="descriptor";
        String desc=descriptor(factory);
        if (!"DAP_Spatializer / Dolby Laboratories".equals(desc)) throw new IllegalStateException(desc);
        step="create"; create(factory);
        step="init"; simple(1);
        step="config"; configure();
        step="device"; device();
        step="buffers"; buffers(input,output);
        step="enable"; simple(4); enabled=true;
        step="level"; parameter(1,new byte[]{1});
        step="tracking"; parameter(3,new byte[]{2});
        step="front"; parameter(6,new byte[24]);
        step="queue";
        long preparedAt = android.os.SystemClock.elapsedRealtime();
        int[] meta=queue();
        requestWorkerPriority(preparedAt);
        return meta;
    }
    int[] start(int input,int output) {
        try { return open(input,output); }
        catch (Exception | LinkageError e) {
            Log.w(TAG,"stage=hidl failed="+step,e);
            close();
            return null;
        }
    }
    void close() {
        if(effect==null)return;
        if(enabled) try {simple(5);} catch(Exception ignored) {}
        try {simple(28);} catch(Exception ignored) {}
        enabled=false; effect=null;
    }
    String stage() { return step; }
}
