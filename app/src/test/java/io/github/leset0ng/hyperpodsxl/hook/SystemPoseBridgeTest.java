package io.github.leset0ng.hyperpodsxl.hook;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class SystemPoseBridgeTest {
    private static void check(boolean flag) { if (!flag) throw new AssertionError(); }
    static final class Fake implements SystemPoseBridge.Port {
        String target="a";
        int id=221, mode=1, reads, writes, reject;
        boolean ignore, badMode, changeOnGet, inactive;
        int activeChecks;
        Runnable duringOutput;
        public boolean active() { activeChecks++; return !inactive; }
        byte[] pose;
        public int output(String address) {
            if (duringOutput!=null) {
                Runnable call=duringOutput;
                duringOutput=null;
                call.run();
            }
            return address.equals(target) ? id : 0;
        }
        public void get(int key,byte[] data) {
            check(key==3 && data.length==2);
            data[0]=(byte)(badMode?0:1);
            data[1]=(byte)mode;
            reads++;
            if (changeOnGet) id++;
        }
        public void set(int key,byte[] data) {
            writes++;
            if (key==3) {
                check(data.length==1 && (data[0]==1 || data[0]==2));
                if (!ignore) mode=data[0];
            } else {
                check(key==6 && data.length==24);
                if (reject>0) { reject--; throw new SecurityException(); }
                pose=data.clone();
            }
        }
    }

    private volatile long now=1200;
    private final ScheduledThreadPoolExecutor worker=new ScheduledThreadPoolExecutor(1);
    private final Fake f=new Fake();
    private final SystemPoseBridge b=new SystemPoseBridge(()->f,()->now,s->{},worker);
    private void flush() throws Exception { worker.submit(()->{}).get(2,TimeUnit.SECONDS); }
    private void step() throws Exception { now+=500; b.send(.25f,.5f,.75f,now); flush(); }
    private void test() throws Exception {
        step(); check(f.writes==0);
        b.route("a",true);
        b.send(0,0,0,now-251); b.send(0,0,0,now+1);
        b.send(Float.NaN,0,0,now); b.send(0,4,0,now);
        flush(); check(f.writes==0);
        CountDownLatch gate=new CountDownLatch(1);
        worker.execute(()->{ try { gate.await(2,TimeUnit.SECONDS); }
            catch(InterruptedException e){throw new AssertionError(e);} });
        for (int i=0;i<200;i++) b.send(0,0,0,++now);
        b.send(.25f,.5f,.75f,++now);
        b.send(0,0,0,now-1); b.send(0,0,0,now);
        gate.countDown(); flush();
        check(f.mode==2 && f.writes==2 && b.tracking());
        ByteBuffer buf=ByteBuffer.wrap(f.pose).order(ByteOrder.LITTLE_ENDIAN);
        check(buf.getLong()==0 && buf.getInt()==0 && buf.getFloat()==.25f
            && buf.getFloat()==-.5f && buf.getFloat()==-.75f);
        int base=f.writes;
        b.playback(false);
        for (int i=0;i<300;i++) b.send(.1f,0,0,++now);
        b.send(.7f,0,0,++now);
        flush(); check(f.writes==base && !b.tracking());
        b.playback(true); flush();
        check(b.tracking() && f.writes==base+1 &&
            ByteBuffer.wrap(f.pose).order(ByteOrder.LITTLE_ENDIAN).getFloat(12)==.7f);
        b.playback(false); b.send(0,0,0,++now); now+=61;
        b.playback(true); flush(); check(!b.tracking() && f.writes==base+1);
        b.send(0,0,0,++now); flush(); check(b.tracking());
        b.playback(false); b.send(1,0,0,++now); b.reset(); flush();
        base=f.writes;
        b.playback(true); flush(); check(!b.tracking() && f.writes==base);
        step(); check(b.tracking());
        CountDownLatch busy=new CountDownLatch(1);
        worker.execute(()->{ try { busy.await(2,TimeUnit.SECONDS); }
            catch(InterruptedException e){throw new AssertionError(e);} });
        base=f.writes;
        b.send(1,0,0,++now); b.playback(false);
        b.send(1,0,0,++now); b.playback(true); now+=100;
        busy.countDown(); flush(); check(!b.tracking() && f.writes==base);
        step(); check(b.tracking());
        // Simulate one ignored mode change at stream startup.
        b.reset(); flush(); b.playback(false);
        f.ignore=true; b.send(1,0,0,++now); b.playback(true); flush();
        check(f.mode==1 && !b.tracking());
        f.ignore=false; now+=25; b.send(.35f,0,0,now); flush();
        check(b.tracking() && f.mode==2 &&
            ByteBuffer.wrap(f.pose).order(ByteOrder.LITTLE_ENDIAN).getFloat(12)==.35f);
        // A persistent rejection must fall back to slow retry after two attempts.
        b.reset(); flush(); b.playback(false); f.ignore=true;
        b.send(1,0,0,++now); b.playback(true); flush();
        for (int ms : new int[]{21,61}) {now+=ms; b.send(1,0,0,now); flush();}
        f.ignore=false; now+=100; b.send(1,0,0,now); flush(); check(!b.tracking());
        step(); check(b.tracking());
        // Security failures never qualify for early retry.
        b.reset(); flush(); b.playback(false); f.reject=1;
        b.send(1,0,0,++now); b.playback(true); flush();
        now+=100; b.send(1,0,0,now); flush(); check(!b.tracking());
        step(); check(b.tracking());
        int r=f.reads, a=f.activeChecks;
        for (int i=0;i<100;i++) { now+=20; b.send(1,0,0,now); flush(); }
        check(f.reads==r+4 && f.activeChecks==a+4);
        f.mode=1; step(); check(f.mode==2 && b.tracking());
        b.reset(); flush();
        check(f.mode==1 && !b.tracking() && Arrays.equals(f.pose,new byte[24]));
        int w=f.writes;
        f.inactive=true;
        step(); check(!b.tracking() && f.writes==w);
        f.inactive=false; f.mode=2;
        step(); check(!b.tracking() && f.writes==w);
        f.mode=1; f.badMode=true;
        step(); check(!b.tracking() && f.writes==w);
        f.badMode=false; f.changeOnGet=true;
        step(); check(!b.tracking() && f.writes==w);
        f.changeOnGet=false; f.ignore=true;
        step(); check(!b.tracking() && f.mode==1);
        f.ignore=false; f.reject=1;
        step(); check(!b.tracking() && f.mode==1);
        step(); check(b.tracking() && f.mode==2);
        w=f.writes; f.target="b";
        step(); check(f.writes==w && !b.tracking());
        b.route("b",true); f.mode=1; step();
        check(b.tracking() && f.mode==2);
        w=f.writes; f.id++;
        step(); check(f.writes==w && !b.tracking());
        f.mode=1; step(); check(b.tracking());
        now+=1200;
        Thread.sleep(1150); flush(); check(!b.tracking() && f.mode==1);
        step(); check(b.tracking());
        b.route("b",false); flush(); check(!b.tracking() && f.mode==1);
        b.route("a",true); f.target="a"; step(); check(b.tracking());
        b.close(); check(worker.awaitTermination(2,TimeUnit.SECONDS));
        check(!b.tracking() && f.mode==1 && Arrays.equals(f.pose,new byte[24]));
        w=f.writes; b.route("a",true); b.send(0,1,0,++now); check(w==f.writes);
    }
    @org.junit.Test public void playbackAndRouteChanges() throws Exception {
        try { test(); } finally { b.close(); }
    }

    @org.junit.Test public void latestDuringRouteCheckIsWrittenOnce() throws Exception {
        try {
            b.route("a",true);
            f.duringOutput=() -> {
                for (int i=1;i<=3;i++) {
                    now+=20;
                    b.send(i*.25f,0,0,now);
                }
            };
            b.send(.1f,0,0,now);
            flush(); flush();
            check(f.writes==2 && b.tracking());
            check(ByteBuffer.wrap(f.pose).order(ByteOrder.LITTLE_ENDIAN).getFloat(12)==.75f);
            f.duringOutput=() -> b.playback(false);
            step();
            check(!b.tracking() && f.mode==1);
        } finally { b.close(); }
    }

    @org.junit.Test public void shortPauseCanResetModeWithoutChangingOutput() throws Exception {
        try {
            b.route("a", true);
            step();
            check(f.mode == 2 && b.tracking());
            b.playback(false);
            f.mode = 1;
            b.send(.7f, 0, 0, ++now);
            b.playback(true);
            flush();
            org.junit.Assert.assertEquals("first write after resume must use WORLD", 2, f.mode);
            check(b.tracking());
        } finally { b.close(); }
    }

    @org.junit.Test public void newClientAfterPlaybackRetainsBoundedStartupRetries() throws Exception {
        try {
            b.route("a",true);
            b.playback(false);
            b.playback(true);
            b.reset();
            b.startSession();
            f.ignore=true;
            b.send(.2f,0,0,++now); flush();
            check(!b.tracking() && f.mode==1);
            f.ignore=false;
            now+=25;
            b.send(.4f,0,0,now); flush();
            check(b.tracking() && f.mode==2);
            b.reset(); flush();
            b.startSession();
            b.send(.1f,0,0,now-61); flush();
            check(!b.tracking() && f.mode==1);
            b.playback(false); b.startSession();
            b.send(.1f,0,0,++now); flush();
            check(!b.tracking() && f.mode==1);
            b.route("b",true); b.playback(true);
            b.send(.3f,0,0,++now); flush();
            check(!b.tracking() && f.mode==1);
        } finally { b.close(); }
    }
}
