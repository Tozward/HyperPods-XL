package io.github.leset0ng.hyperpodsxl.hook;

import org.junit.Test;
import static org.junit.Assert.*;

public class ManualProfileSelectionTest {
    private final ManualProfileSelection selection = new ManualProfileSelection();

    @Test public void onlyMatchingUiIdentitiesCount() {
        for (String name : new String[]{"com.android.settings","com.android.systemui"}) {
            assertTrue(ManualProfileSelection.trustedUi(name,1000,1000,1000));
            assertFalse(ManualProfileSelection.trustedUi(name,1000,1001,1000));
            assertFalse(ManualProfileSelection.trustedUi(name,1000,1000,1001));
        }
        assertFalse(ManualProfileSelection.trustedUi("com.android.bluetooth",1002,1002,1002));
        assertFalse(ManualProfileSelection.trustedUi(null,1000,1000,1000));
    }
    private boolean keep(long now) { return selection.keep("pods",now,false,false,false); }

    @Test public void automaticReconnectAndStaleUiNeverOverrideYield() {
        selection.source("mac",true);
        assertFalse(keep(10));
        selection.request("other",10,10);
        assertFalse(keep(11));
        selection.request("pods",10,10);
        assertFalse(keep(8010));
        selection.request("pods",20,10);
        assertFalse(keep(21));
    }
    @Test public void samePeerCanKeepPlayingUntilAnActualSourceChange() {
        selection.source("mac",true);
        selection.request("pods",10,11);
        assertTrue(keep(2500));
        selection.source("MAC",true);
        assertTrue(keep(12000));
        selection.source("other",true);
        assertFalse(keep(12001));
    }
    @Test public void laterRemotePlaybackAndCallsStillYield() {
        selection.request("pods",10,11);
        selection.source("mac",true);
        assertFalse(keep(12));
        selection.request("pods",13,14);
        assertTrue(keep(15));
        selection.source("mac",false);
        assertFalse(keep(16));
    }
    @Test public void disconnectPlaybackOwnershipOrReverseEndsSelection() {
        for (int i=0; i<4; i++) {
            selection.source("mac",true);
            selection.request("pods",10,11);
            assertTrue(keep(15));
            if (i==0) selection.clear();
            assertFalse(selection.keep("pods",16,i==1,i==2,i==3));
            assertFalse(keep(17));
        }
    }
}
