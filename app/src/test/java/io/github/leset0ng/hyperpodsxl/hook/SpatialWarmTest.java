package io.github.leset0ng.hyperpodsxl.hook;
import java.util.concurrent.*;
public class SpatialWarmTest {
    static void ok(boolean condition){if(!condition)throw new AssertionError();}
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
}
