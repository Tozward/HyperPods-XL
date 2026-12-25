package io.github.leset0ng.hyperpodsxl.hook;
import io.github.leset0ng.hyperpodsxl.protocol.Event;
import java.util.Map;
import java.util.concurrent.*;
public class SpatialWarmTest {
    static void ok(boolean condition){if(!condition)throw new AssertionError();}
    @org.junit.Test public void pendingPlayerWaitsForAConfirmedClaim(){
        SpatialWarm w=new SpatialWarm("a",4,100,true,true,true);
        w.ownerReady(120);
        ok(!w.maySubscribe());
        ok(!w.claim("b",130));
        ok(w.claim("a",140));
        ok(w.maySubscribe());
        w.cancel();
        ok(!w.maySubscribe());
    }
    @org.junit.Test public void preparationIsBoundedAndCancelable()throws Exception{
        long t=1000000L;
        SpatialWarm w=new SpatialWarm("a",5,t,false);
        ok(!w.claim("a",t));ok(!w.valid("b",t));
        w.wear(t+1200); w.wear(t+4000);
        ok(w.deadline==t+16200);
        ok(!w.claim("b",t+4001));ok(!w.claim("a",t+16200));
        w.wear(t+20000);ok(!w.valid("a",t+20000));
        SpatialWarm active=new SpatialWarm("a",6,t,true);
        ok(active.claim("a",t+14999));ok(!active.claim("a",t+14999));
        ok(active.valid("a",t+15001));active.cancel();ok(!active.valid("a",t+15001));
        ok(!SpatialWarm.fresh(t,t+1)&&!SpatialWarm.fresh(t,t-61)&&!SpatialWarm.fresh(t,0));
        ok(SpatialWarm.fresh(t,t-60)&&SpatialWarm.fresh(t,t));
        ExecutorService pool=Executors.newSingleThreadExecutor();
        try {
            for (int i=0;i<1000;i++){
                SpatialWarm x=new SpatialWarm("a",i,t,false);
                Future<Boolean> f=pool.submit(()->x.await(true,t+1));
                if(i%2==0){x.wear(t+1);ok(x.claim("a",t+2));}
                else x.cancel();
                ok(f.get(1,TimeUnit.SECONDS)==(i%2==0));
            }
        }finally {pool.shutdownNow();}
    }

    @org.junit.Test public void discoveryNeverSubscribesBeforePlayback() {
        SpatialWarm shared=new SpatialWarm("a",1,100,true,true);
        ok(!shared.maySubscribe());
        ok(!shared.claim("b",200) && !shared.maySubscribe());
        ok(shared.claim("a",300) && shared.maySubscribe());
        shared.cancel();
        ok(!shared.maySubscribe());
        SpatialWarm local=new SpatialWarm("a",2,100,false);
        ok(!local.maySubscribe());
        local.wear(101);
        ok(local.maySubscribe());
        SpatialWarm expired=new SpatialWarm("a",3,100,true,true);
        ok(!expired.claim("a",100+SpatialWarm.WINDOW) && !expired.maySubscribe());
    }

    @org.junit.Test public void explicitIdleCanDiscoverWithoutOwningOrInterruptingThePeer() {
        MotionOwner owner=new MotionOwner();
        String self="02:00:00:00:00:11", peer="02:00:00:00:00:22";
        ok(!owner.sharedReady(self,false));
        owner.observe(new Event.AudioSource(0,peer),100);
        ok(owner.sharedReady(self,false) && !owner.localIdle(self,0));
        owner.observe(new Event.AudioSource(2,peer),200);
        ok(!owner.sharedReady(self,false) && owner.blocked(self));
        owner.observe(new Event.AudioSource(1,self),300);
        ok(!owner.sharedReady(self,false) && owner.blocked(self));
        owner.observe(new Event.AudioSource(2,self),350);
        ok(!owner.sharedReady(self,false) && owner.sharedReady(self,true));
        owner.observe(new Event.AudioSource(0,self),400);
        owner.observe(new Event.SmartRouting(peer,false,false,false,null,301,false,null,null),420);
        ok(!owner.sharedReady(self,false));
        owner.clear();
        ok(!owner.sharedReady(self,false));
    }

    @org.junit.Test public void onlyOneMatchingDescriptorMaySeedAFreshSubscription() {
        ok(SpatialWarm.service("a","A",Map.of(17,true))==17);
        ok(SpatialWarm.service("b","a",Map.of(17,true))<0);
        ok(SpatialWarm.service("a","a",null)<0);
        ok(SpatialWarm.service("a","a",Map.of(17,true,18,true))<0);
        ok(SpatialWarm.service("a","a",Map.of(0,true))<0);
        ok(SpatialWarm.service("a","a",Map.of(256,true))<0);
    }

    @org.junit.Test public void laterOwnershipCanPrimeBeforePlayButCannotExtendOrReviveTheWindow() throws Exception {
        SpatialWarm shared=new SpatialWarm("a",1,100,true,true);
        shared.ownerReady(110);
        ok(shared.awaitSubscription(111) && shared.maySubscribe() && !shared.claimed);
        ok(shared.deadline==15100);
        shared.cancel();
        shared.ownerReady(112);
        ok(!shared.maySubscribe());
        SpatialWarm expired=new SpatialWarm("a",2,100,true,true);
        expired.ownerReady(15100);
        ok(!expired.maySubscribe());
    }

    @org.junit.Test public void descriptorDoesNotAuthorizeASubscription() {
        MotionOwner owner=new MotionOwner();
        String self="02:00:00:00:00:11", peer="02:00:00:00:00:22";
        owner.observe(new Event.AudioSource(0,peer),100);
        ok(!owner.mayStream(self,0,true,110));
        ok(owner.mayStream(self,1,false,110));
        owner.observe(new Event.AudioSource(2,self),120);
        ok(!owner.mayStream(self,0,false,121));
        ok(owner.mayStream(self,0,true,121));
        ok(!owner.mayStream(self,0,true,30121));
        owner.observe(new Event.AudioSource(2,peer),130);
        ok(!owner.mayStream(self,1,true,140));
        owner.observe(new Event.AudioSource(1,self),150);
        ok(!owner.mayStream(self,1,true,151));
    }

    @org.junit.Test public void replayTwoLongIdleRoutesWithoutReusingAnOldPose() {
        String self="02:00:00:00:00:11", peer="02:00:00:00:00:22";
        var owner=new MotionOwner();
        var services=Map.of(17,true);
        for (long delay : new long[]{38995,77579}) {
            owner.observe(new Event.AudioSource(0,peer),1);
            SpatialWarm warm=new SpatialWarm("a",1,1,true,true);
            ok(owner.sharedReady(self,false) && !warm.maySubscribe());
            ok(!warm.claim("a",delay) && !SpatialWarm.fresh(delay,5));
            ok(!owner.mayStream(self,0,true,delay));
            owner.observe(new Event.AudioSource(2,self),delay+1);
            ok(owner.mayStream(self,0,true,delay+1));
            var fresh=new MotionResume.Attempt(SpatialWarm.service("a","a",services),true);
            ok(!fresh.accept(fresh,-1) && !fresh.accept(fresh,18) && fresh.accept(fresh,17));
            owner.observe(new Event.AudioSource(2,peer),delay+2);
            ok(!owner.mayStream(self,1,true,delay+3));
        }
    }

    @org.junit.Test public void sourceBeforePlayerDoesNotCancelOrClaimDiscovery() {
        String self="02:00:00:00:00:11", peer="02:00:00:00:00:22";
        MotionOwner owner=new MotionOwner();
        owner.observe(new Event.AudioSource(0,peer),100);
        SpatialWarm w=new SpatialWarm("a",3,100,true,true);
        owner.observe(new Event.AudioSource(2,self),101);
        ok(owner.sharedReady(self,true) && !owner.mayStream(self,0,false,101));
        ok(!w.maySubscribe() && owner.mayStream(self,0,true,110));
        ok(w.claim("a",111) && w.maySubscribe());
        owner.observe(new Event.AudioSource(2,peer),112);
        ok(!owner.sharedReady(self,true) && !owner.mayStream(self,1,true,113));
    }

    @org.junit.Test public void onlyConfirmedSoleLocalPeerRetiresStaleRemoteMedia() {
        String self="02:00:00:00:00:11", peer="02:00:00:00:00:22";
        var owner=new MotionOwner();
        var local=new io.github.leset0ng.hyperpodsxl.protocol.ConnectedPeer(self,0,0);
        var remote=new io.github.leset0ng.hyperpodsxl.protocol.ConnectedPeer(peer,0,0);
        owner.observe(new Event.SmartRouting(peer,false,false,false,null,301,false,null,null),99,self);
        owner.observe(new Event.AudioSource(2,peer),100,self);
        owner.observe(new Event.ConnectedDevices(java.util.List.of(local,remote)),101,self);
        ok(!owner.mayStream(self,1,true,102));
        owner.observe(new Event.ConnectedDevices(java.util.List.of(remote)),103,self);
        ok(!owner.mayStream(self,1,true,104));
        owner.observe(new Event.ConnectedDevices(java.util.List.of(local)),105,self);
        ok(owner.localIdle(self,1) && !owner.mayStream(self,0,true,106));
        owner.observe(new Event.AudioSource(1,peer),107,self);
        owner.observe(new Event.ConnectedDevices(java.util.List.of(local)),108,self);
        ok(owner.blocked(self) && !owner.mayStream(self,1,true,109));
    }
}
