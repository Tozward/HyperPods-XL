package io.github.leset0ng.hyperpodsxl.hook;

import io.github.leset0ng.hyperpodsxl.protocol.*;
import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class MediaStandbyTest {
    private static final String LOCAL = "02:00:00:00:00:11";
    private static final String REMOTE = "02:00:00:00:00:22";
    private static SmartRoutingSnapshot state(int source, boolean reverse) {
        return new SmartRoutingSnapshot(false,1,null,source,source != 0,true,reverse);
    }
    private static boolean retain(SmartRoutingSnapshot s, int local, int remote) {
        return HostSmartRouting.retainMediaProfiles("shennong",37,s,local,remote,true);
    }
    @Test public void noOwnershipOrRemotePlaybackCanLeaveProfilesIdle() {
        assertTrue(retain(state(0,false),100,0));
        assertTrue(retain(state(2,false),301,301));
    }
    @Test public void callsReverseAndUnknownSourcesKeepUpstreamBehavior() {
        assertFalse(retain(state(1,false),100,0));
        assertFalse(retain(state(2,false),401,301));
        assertFalse(retain(state(2,false),100,501));
        assertFalse(retain(state(2,true),100,301));
        assertFalse(retain(state(9,false),100,0));
    }
    @Test public void noChangeForOtherDevicesOrDisconnectedProfiles() {
        SmartRoutingSnapshot s=state(2,false);
        assertFalse(HostSmartRouting.retainMediaProfiles("other",37,s,100,301,true));
        assertFalse(HostSmartRouting.retainMediaProfiles("shennong",36,s,100,301,true));
        assertFalse(HostSmartRouting.retainMediaProfiles("shennong",37,s,100,301,false));
        assertFalse(retain(new SmartRoutingSnapshot(),100,301));
    }
    @Test public void retainedConnectionStillNeedsClaimOnLocalPlay() {
        SmartRoutingPolicy policy = new SmartRoutingPolicy();
        policy.onControl(new Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID,List.of(1)));
        Event.AudioSource music = new Event.AudioSource(2,REMOTE);
        var yieldActions = policy.onAudioSource(LOCAL,music,true,false);
        assertTrue(yieldActions.contains(SmartRoutingAction.PauseLocalMedia.INSTANCE));
        assertTrue(yieldActions.contains(SmartRoutingAction.DisconnectAudio.INSTANCE));
        assertTrue(retain(policy.snapshot(LOCAL),301,301));
        assertTrue(policy.onAudioSource(LOCAL,music,true,false).isEmpty());
        assertTrue(policy.requestTakeOver(LOCAL,false,false,true,100,"phone").isEmpty());
        var reclaim = policy.requestTakeOver(LOCAL,false,false,true,301,"phone");
        assertTrue(reclaim.contains(SmartRoutingAction.ClaimedAudio.INSTANCE));
        assertFalse(retain(policy.snapshot(LOCAL),301,301));
    }
    @Test public void onlyRecentMediaEdgesQualifyOnWearing() {
        assertTrue(HostSmartRouting.recentMediaStart(100, 1600, 301));
        assertFalse(HostSmartRouting.recentMediaStart(100, 1601, 301));
        assertFalse(HostSmartRouting.recentMediaStart(-1, 0, 301));
        assertFalse(HostSmartRouting.recentMediaStart(100, 99, 301));
        for (int score : new int[]{100, 201, 401, 501})
            assertFalse(HostSmartRouting.recentMediaStart(100, 200, score));
    }
}
