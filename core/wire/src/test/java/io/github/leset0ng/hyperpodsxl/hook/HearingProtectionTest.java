package io.github.leset0ng.hyperpodsxl.hook;
import static io.github.leset0ng.hyperpodsxl.hook.HearingProtection.*;
import static org.junit.Assert.*;
import org.junit.Test;
import java.util.*;
public class HearingProtectionTest {
    @Test public void bothWireRepresentations() {
        assertEquals(1, value(new int[]{1,0,0,0}));
        assertEquals(82, value(List.of(82,0,0,0)));
        for (Object bad : List.of(new int[]{},new int[]{1,1},List.of("1"),List.of(2,0,1),List.of(2,0,0,0,0)))
            assertEquals(-1, value(bad));
        assertEquals(-1, value(null));
    }
    @Test public void requiresLiveReport() {
        Map<Integer,int[]> m = new HashMap<>(Map.of(55,new int[]{1},56,new int[]{82},257,new int[]{1}));
        assertFalse(visible(m,"A3065",false));
        assertFalse(visible(m,"A2698",true));
        assertFalse(visible(Map.of(55,List.of(3)),"A3065",true));
        assertTrue(canSend(m,"A3065",true,List.of(2)));
        assertFalse(canSend(m,"A3065",true,List.of(2,0)));
        assertFalse(canSend(m,"A3065",true,List.of(1)));
        assertFalse(canSend(m,"A3065",true,List.of(3)));
        clearReports(m);
        assertEquals(Set.of(257),m.keySet());
        assertFalse(canSend(m,"A3065",true,List.of(2)));
    }
    @Test public void settingDoesNotProveProtection() {
        var m = new HashMap<>(Map.of(55,List.of(1),56,List.of(82),13,List.of(3)));
        assertEquals(Status.UNKNOWN,status(m));
        m.put(257,List.of(2));
        assertEquals(Status.ENVIRONMENT_OFF,status(m));
        m.put(13,List.of(4));
        assertEquals(Status.ENVIRONMENT_OFF,status(m));
        m.put(257,List.of(1));
        assertEquals(Status.CONFIGURED,status(m));
        m.put(13,List.of(1));
        assertEquals(Status.MODE_OFF,status(m));
        m.put(13,List.of(2));
        assertEquals(Status.CONFIGURED,status(m));
        m.put(56,List.of(81));
        assertEquals(Status.UNKNOWN,status(m));
        m.put(55,List.of(2));
        assertEquals(Status.DISABLED,status(m));
    }
}
