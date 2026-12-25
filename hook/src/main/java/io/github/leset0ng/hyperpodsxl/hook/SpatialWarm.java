package io.github.leset0ng.hyperpodsxl.hook;

/** One operation per connection. The audio/pose producer never waits on this object. */
final class SpatialWarm {
    static final long WINDOW=15000L;
    final String device;
    final long op;
    final boolean playerPending;
    volatile boolean discoveryOnly;
    volatile boolean worn,claimed,cancelled;
    volatile long deadline;
    SpatialWarm(String device,long op,long now,boolean worn){
        this(device,op,now,worn,false);
    }
    SpatialWarm(String device,long op,long now,boolean worn,boolean discoveryOnly){
        this(device,op,now,worn,discoveryOnly,false);
    }
    SpatialWarm(String device,long op,long now,boolean worn,boolean discoveryOnly,boolean playerPending){
        this.playerPending=playerPending;
        this.discoveryOnly=discoveryOnly;
        this.device=device; this.op=op; this.worn=worn; deadline=now+WINDOW;
    }
    boolean maySubscribe() {
        return worn && !cancelled && (!discoveryOnly || claimed);
    }
    synchronized void ownerReady(long now) {
        if (!playerPending && discoveryOnly && !cancelled && !claimed && now < deadline) {
            discoveryOnly=false;
            notifyAll();
        }
    }
    synchronized boolean awaitSubscription(long now) {
        if (!maySubscribe() && !cancelled && now<deadline) {
            try {wait(deadline-now);}
            catch(InterruptedException e){Thread.currentThread().interrupt();return false;}
        }
        return !cancelled;
    }
    synchronized void wear(long now) {
        if (!worn && !cancelled && now<deadline) {
            worn=true;
            deadline=now+WINDOW;
            notifyAll();
        }
    }
    synchronized void cancel() {cancelled=true;notifyAll();}
    synchronized boolean claim(String address,long now) {
        if (!worn || !valid(address,now) || claimed) return false;
        claimed=true;
        notifyAll();
        return true;
    }
    boolean valid(String address,long now) {
        return !cancelled && device.equals(address) && (claimed || now<deadline);
    }
    synchronized boolean await(boolean needClaim,long now) {
        if (!cancelled && !(needClaim?claimed:worn) && now<deadline) {
            try {wait(deadline-now);}
            catch(InterruptedException e){Thread.currentThread().interrupt();return false;}
        }
        return !cancelled;
    }
    static int service(String address, String bound, java.util.Map<Integer,?> descriptors) {
        if (address==null || address.isEmpty() || !address.equalsIgnoreCase(bound)
                || descriptors==null || descriptors.size()!=1) return -1;
        int id=descriptors.keySet().iterator().next();
        return id>=1 && id<=255 ? id : -1;
    }
    static boolean fresh(long now,long sample) {
        return sample>0 && sample<=now && now-sample<=60;
    }
}
