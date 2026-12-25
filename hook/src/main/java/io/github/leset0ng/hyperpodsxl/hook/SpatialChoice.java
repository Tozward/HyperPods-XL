package io.github.leset0ng.hyperpodsxl.hook;

/** State machine owned by the tracker looper. Remember only a confirmed explicit choice. */
final class SpatialChoice {
    private String attempted="", pending="";
    private int requested=-1;
    void reset() { attempted=pending=""; requested=-1; }
    void rearm() { attempted=""; }
    void request(String key,int mode) { pending=key; requested=mode; attempted=key; }
    String confirm(int mode, boolean busy) {
        if (busy || requested<0) return "";
        String key=mode==requested ? pending : "";
        pending=""; requested=-1;
        return key;
    }
    static boolean eligible(boolean worn,boolean connected,boolean routed,boolean available,
                            boolean normal,boolean blocked,boolean local,boolean busy) {
        return worn && connected && routed && available && normal && !blocked && local && !busy;
    }
    int choose(String key,int wanted,int actual) {
        if (key.isEmpty() || requested>=0 || key.equals(attempted) || actual<0) return -1;
        attempted=key;
        return wanted>=0 && wanted<=2 && wanted!=actual ? wanted : -1;
    }
}
