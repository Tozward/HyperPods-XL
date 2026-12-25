package io.github.leset0ng.hyperpodsxl.hook;
public class SpatialChoiceTest {
    static void check(boolean v){if(!v)throw new AssertionError();}
    @org.junit.Test public void rememberOnlyConfirmedChoices() {
        for(int i=0;i<256;i++) check(SpatialChoice.eligible((i&1)!=0,(i&2)!=0,(i&4)!=0,(i&8)!=0,
            (i&16)!=0,(i&32)==0,(i&64)!=0,(i&128)==0)==(i==255));
        SpatialChoice s=new SpatialChoice();
        for(int m=0;m<3;m++) {
            s.request("A",m);check(s.confirm(1,true).isEmpty());
            check(s.confirm(m,false).equals("A"));
            check(s.confirm(m,false).isEmpty());
            check(s.choose("A",m,3)==-1);
            s.reset();check(s.choose("A",m,(m+1)%3)==m);
            check(s.choose("A",m,(m+1)%3)==-1);
            check(s.choose("B",m,m)==-1);
            check(s.choose("A",m,(m+1)%3)==m);
            s.request("A",m);s.reset();check(s.confirm(m,false).isEmpty());
            s.request("B",m);check(s.confirm((m+1)%3,false).isEmpty());
        }
    }
}
