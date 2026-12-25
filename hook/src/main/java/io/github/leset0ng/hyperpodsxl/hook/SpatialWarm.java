package io.github.leset0ng.hyperpodsxl.hook;

/** One operation per connection. The audio/pose producer never waits on this object. */
final class SpatialWarm {
    static final long WINDOW=15000L;
    final String device;
    final long op;
    volatile boolean worn,claimed,cancelled;
    volatile long deadline;
    SpatialWarm(String device,long op,long now,boolean worn){
        this.device=device; this.op=op; this.worn=worn; deadline=now+WINDOW;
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
    static boolean fresh(long now,long sample) {
        return sample>0 && sample<=now && now-sample<=60;
    }
}
