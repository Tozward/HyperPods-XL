package io.github.leset0ng.hyperpodsxl.hook;
import org.junit.Test;
import static org.junit.Assert.*;

public class AdapterLookupTest {
    static class Modern {
        static Modern getAdapterService() { return null; }
        static Modern deprecatedGetAdapterService() { throw new AssertionError(); }
    }
    static class Legacy {
        Legacy getAdapterService() { throw new AssertionError(); }
        public static synchronized Legacy deprecatedGetAdapterService() { return new Legacy(); }
    }
    static class Wrong {
        static Object getAdapterService() { return new Object(); }
    }
    static class Wear {
        public void t(Object c, Object d, String state) {}
        public boolean v(Object c, Object d, int key, Object profile) { return false; }
    }
    @Test public void keepsStoppedService() throws Exception { assertNull(AdapterLookup.get(Modern.class)); }
    @Test public void findsLegacyGetter() throws Exception { assertTrue(AdapterLookup.get(Legacy.class) instanceof Legacy); }
    @Test public void rejectsWrongReturn() {
        assertThrows(NoSuchMethodException.class, () -> AdapterLookup.get(Wrong.class));
    }
    @Test public void shennongWearPlaybackIsNotTheStateCallback() throws Exception {
        assertEquals("v", AirCoreMethods.unique(Wear.class, boolean.class,
            Object.class, Object.class, int.class, Object.class).getName());
    }
}
