package io.github.leset0ng.hyperpodsxl.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/** Event driven. No media session control, polling, audio focus or player metadata. */
final class SpatialMemory extends AudioManager.AudioPlaybackCallback implements Runnable {
    private static final String LIVE="xl_spatial_live_v1", TAG="XL-State24";
    private final HostSpatialTracker tracker;
    private final Context context;
    private final Handler handler;
    private final AudioManager audio;
    private final SharedPreferences prefs;
    private final SpatialChoice state=new SpatialChoice();
    private final Runnable apply=this::restore;
    private final String process=identity();
    private Method uid,active;
    private String app="", last="", live="";
    private long lastAt;
    private boolean used,connected,rechecked,discoveryStarted;
    private boolean worn,registered,scheduled,ambiguous;
    private volatile boolean closed;
    private volatile boolean samePlayback;
    boolean stillPlaying() {return !closed && samePlayback;}
    SpatialMemory(HostSpatialTracker tracker, Context context, Handler handler,
                  AudioManager audio, SharedPreferences prefs) {
        this.tracker=tracker; this.context=context; this.handler=handler;
        this.audio=audio; this.prefs=prefs;
    }
    private final Runnable prepare=this::arm;
    void signal() {handler.post(this::routeEvent);}
    private void routeEvent(){
        if (closed) return;
        tracker.checkWarm();
        schedule();
    }
    void link(boolean readback) {
        if (readback) return;
        connected=true;
        if (!app.isEmpty()) used=true;
        schedule();
    }
    private void arm() {
        if (closed || !registered || used || !connected || ambiguous || !app.isEmpty()) return;
        String k=key(tracker.memoryDevice(),"");
        if (k.isEmpty() || prefs.getInt("last_"+k,-1)!=SpatialWire.MODE_HEAD_TRACKING) return;
        if (tracker.beginWarm(worn,false)) used=true;
    }
    void retryPlayback() {
        state.rearm();
        if (!closed && !ambiguous && worn && !app.isEmpty()) schedule();
    }
    @Override public void run() {
        if (audio==null || closed) return;
        try {
            uid=AudioPlaybackConfiguration.class.getMethod("getClientUid");
            active=AudioPlaybackConfiguration.class.getMethod("isActive");
            audio.registerAudioPlaybackCallback(this,handler);
            registered=true;
            update(audio.getActivePlaybackConfigurations());
        } catch (Exception | LinkageError e) { Log.w(TAG,"player attribution unavailable"); }
    }
    @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
        if (!closed) update(configs);
    }
    private void update(List<AudioPlaybackConfiguration> configs) {
        String next="";
        boolean multi=false;
        try {
            int player=-1;
            for (AudioPlaybackConfiguration c:configs) {
                if (c.getAudioAttributes().getUsage()!=AudioAttributes.USAGE_MEDIA ||
                        !Boolean.TRUE.equals(active.invoke(c))) continue;
                int id=(Integer)uid.invoke(c);
                if (id<0 || (player!=-1 && id!=player)) { multi=true; break; }
                player=id;
            }
            if (!multi && player>=0) {
                String[] names=context.getPackageManager().getPackagesForUid(player);
                if (names!=null && names.length==1) next=(player/100000)+"/"+names[0];
                else multi=true;
            }
        } catch (Exception | LinkageError e) { multi=true; next=""; }
        if (ambiguous==multi && next.equals(app)) return;
        // A delayed retry belongs to the old player. It must not block the
        // next route's prepare event or apply an obsolete choice.
        cancelRestore();
        samePlayback=false;
        if (!app.isEmpty()) {last=app;lastAt=SystemClock.elapsedRealtime();}
        discoveryStarted=false;
        ambiguous=multi; app=next;
        if (ambiguous) last="";
        if (ambiguous || app.isEmpty()) tracker.cancelWarm("player change");
        state.rearm();
        if (!app.isEmpty()) {
            // The pre-play opportunity ends on first local media, never warm on a later pause.
            if (connected) used=true;
            schedule();
        }
    }
    private void cancelRestore() {
        handler.removeCallbacks(apply);
        scheduled=false;
        rechecked=false;
    }
    void routeInterrupted() {
        samePlayback=false;
        state.rearm();
    }
    // A2DP can be retired and reopened without the AACP connection changing.
    void routeLost() {
        cancelRestore();
        routeInterrupted();
        used = !app.isEmpty();
        handler.removeCallbacks(prepare);
    }
    void connection() {
        connected=false; used=false; discoveryStarted=false;
        handler.removeCallbacks(prepare);
        state.reset(); worn=false; samePlayback=false; last="";
        cancelRestore();
    }
    void wearing(boolean value) {
        if (worn!=value) state.rearm();
        worn=value;
        if (!value) samePlayback=false;
        if (value) {
            tracker.warmWorn();
            schedule();
        }
    }
    void schedule() {
        if (closed || scheduled) return;
        if (app.isEmpty()) {
            if (connected && !used && !ambiguous) {
                handler.removeCallbacks(prepare);
                handler.post(prepare);
            }
            return;
        }
        if (!worn) return;
        boolean prepared=tracker.hasWarm() || tracker.fastPlayback();
        scheduled=prepared ? handler.post(apply) : handler.postDelayed(apply,180);
    }
    private static String key(String address,String player) {
        if (address==null || address.isEmpty()) return "";
        try {
            byte[] hash=MessageDigest.getInstance("SHA-256").digest(
                (address+"|"+player).getBytes(StandardCharsets.UTF_8));
            StringBuilder b=new StringBuilder("xl_choice_v1_");
            for (int i=0;i<16;i++) b.append(Integer.toHexString((hash[i]&255)+256).substring(1));
            return b.toString();
        } catch (Exception e) { return ""; }
    }
    void manual(String address,int wanted,int prior) {
        if (ambiguous || !registered) return;
        String player=app;
        if (player.isEmpty() && SystemClock.elapsedRealtime()-lastAt<30000) player=last;
        String k=key(address,player);
        if (k.isEmpty()) return;
        state.request(k,wanted);
        initialKey=key(address,"");
        initialMode=prior==SpatialWire.MODE_OFF ? SpatialWire.MODE_OFF : SpatialWire.MODE_FIXED;
    }
    private int initialMode;
    private String initialKey="";
    void abandon() { state.confirm(-1,false); }
    void applied(String address,int mode) {
        String k=key(address,"");
        if (!k.isEmpty() && prefs.getInt("last_"+k,-1)!=mode) prefs.edit().putInt("last_"+k,mode).apply();
    }
    private void restore() {
        scheduled=false;
        if (closed || !registered || ambiguous || app.isEmpty() || !worn) return;
        try {
            update(audio.getActivePlaybackConfigurations());
            if (app.isEmpty() || scheduled) return;
            String device=tracker.memoryDevice();
            String k=key(device,app);
            if (k.isEmpty()) return;
            int saved=prefs.getInt(k,prefs.getInt(key(device,""),-1));
            // Playback callbacks can precede both isMusicActive and AACP source.
            // Only discover on a known idle link. Never infer ownership here.
            if (saved==SpatialWire.MODE_HEAD_TRACKING && connected && !discoveryStarted
                    && tracker.fastPlayback() && !tracker.hasWarm() && !tracker.automaticRouteReady()) {
                discoveryStarted=tracker.beginWarm(worn,true);
            }
            if (!tracker.mayRestore(worn)) {
                boolean warm=tracker.hasWarm();
                if (warm) tracker.checkWarm();
                if (!rechecked && (warm || tracker.fastPlayback())) {
                    rechecked=true;
                    scheduled=handler.postDelayed(apply,warm ? 60 : 180);
                }
                return;
            }
            if (saved!=SpatialWire.MODE_HEAD_TRACKING) tracker.cancelWarm("different preference");
            else if (!tracker.automaticRouteReady()) return; // Wait for source/ownership, never claim it.
            // Never override a system-side disable unless an explicit XL OFF for a
            // different player was the reason we left this particular device off.
            if (tracker.spatialMode()==SpatialWire.MODE_OFF && saved>0 &&
                    prefs.getInt("last_"+key(device,""),-1)!=SpatialWire.MODE_OFF) return;
            int next=state.choose(k,saved,tracker.spatialMode());
            if (next<0) return;
            Log.w(TAG,"restore mode="+next+" appSpecific="+prefs.contains(k));
            samePlayback=true;
            tracker.applyMode(next,true);
        } catch (RuntimeException e) { Log.w(TAG,"restore skipped"); }
    }
    private static String identity() {
        try (BufferedReader r=new BufferedReader(new FileReader("/proc/self/stat"))) {
            String s=r.readLine();
            return android.os.Process.myPid()+":"+Long.parseLong(s.substring(s.lastIndexOf(')')+2).split(" ")[19]);
        } catch (Exception e) {return "";}
    }
    void changed() {
        if (closed) return;
        int mode=tracker.spatialMode();
        boolean busy=tracker.spatialPending();
        String k=state.confirm(mode,busy);
        if (!k.isEmpty()) {
            SharedPreferences.Editor edit=prefs.edit();
            if (!initialKey.isEmpty() && !prefs.contains(initialKey)) edit.putInt(initialKey,initialMode);
            edit.putInt("last_"+initialKey,mode).putInt(k,mode).apply();
            Log.w(TAG,"saved mode="+mode+" scope="+(k.equals(key(tracker.memoryDevice(),""))?"device":"app"));
        }
        if (!tracker.audioRoute() || !tracker.spatialAvailable()) state.rearm();
        String now=mode+":"+(busy?1:0)+":"+(tracker.spatialAvailable()?1:0)+":"+
                (tracker.audioRoute()?1:0)+":"+(tracker.isTrackingActive()?1:0);
        if (now.equals(live)) return;
        if (tracker.hasWarm() && (!tracker.audioRoute() || !tracker.spatialAvailable() ||
                mode==SpatialWire.MODE_OFF)) handler.post(this::routeEvent);
        live=now;
        if (!process.isEmpty()) prefs.edit().putString(LIVE,process+":"+now+":"+SystemClock.elapsedRealtime()).apply();
        Log.w(TAG,"state="+now);
        if (!busy) schedule();
    }
    void close() {
        closed=true;
        handler.removeCallbacks(apply);
        handler.removeCallbacks(prepare);
        if (registered) try {audio.unregisterAudioPlaybackCallback(this);} catch (RuntimeException ignored) {}
        prefs.edit().remove(LIVE).apply();
    }
}
