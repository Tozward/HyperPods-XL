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

    @Test public void idleSourceAndScoreCanArriveInEitherOrder() {
        for (boolean sourceFirst : new boolean[]{false, true}) {
            var gate = new HostSmartRouting.PeerStandby();
            assertFalse(gate.update(sourceFirst, state(0,false), sourceFirst ? 301 : 100));
            assertFalse(gate.eligible());
            assertTrue(gate.update(!sourceFirst, state(0,false), 100));
            assertTrue(gate.eligible());
            assertFalse(gate.update(true, state(0,false), 100));
            assertTrue(gate.update(false, state(0,false), 501));
            assertFalse(gate.eligible());
            assertTrue(gate.update(false, state(0,false), 100));
            gate.reset();
            assertFalse(gate.update(false, state(0,false), 100));
            assertFalse(gate.eligible());
        }
    }

    @Test public void standbyRevocationRequiresANewIdleSourceReport() {
        for (var busy : List.of(state(1,false), state(2,false), state(0,true),
                new SmartRoutingSnapshot(), new SmartRoutingSnapshot(true,1,null,0,false,true,false))) {
            var gate = new HostSmartRouting.PeerStandby();
            assertTrue(gate.update(true, state(0,false), 100));
            assertTrue(gate.update(true, busy, 100));
            assertFalse(gate.eligible());
            assertFalse(gate.update(false, state(0,false), 100));
            assertFalse(gate.eligible());
        }
    }

    @Test public void lateIdleScorePermitsOnlyOneFreshInboundAfterRelease() {
        var policy = new SmartRoutingPolicy();
        var gate = new HostSmartRouting.PeerStandby();
        var link = new MediaHandoff();
        policy.onControl(new Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, List.of(1)));
        policy.onSmartRouting(new Event.SmartRouting(REMOTE, false, false, false, null, 301, false, null, null));
        var actions = policy.onAudioSource(LOCAL, new Event.AudioSource(2, REMOTE), true, false);
        assertTrue(actions.contains(SmartRoutingAction.DisconnectAudio.INSTANCE));
        assertTrue(link.beginRelease());
        link.releaseResult(true, 100);
        assertEquals(MediaHandoff.NONE, link.disconnected(200));
        policy.onAudioSource(LOCAL, new Event.AudioSource(0, REMOTE), false, false);
        assertFalse(gate.update(true, policy.snapshot(LOCAL), policy.activeRemoteScore(LOCAL)));
        assertFalse(link.admitStandby(30_000, true));
        var idle = new Event.SmartRouting(REMOTE, false, false, false, null, 100, false, null, null);
        assertTrue(policy.onSmartRouting(idle).isEmpty());
        assertTrue(gate.update(false, policy.snapshot(LOCAL), policy.activeRemoteScore(LOCAL)));
        link.peerIdle(gate.eligible());
        assertFalse(link.admitStandby(40_000, false));
        assertTrue(link.admitStandby(40_001, true));
        assertFalse(link.admitStandby(40_002, true));
        assertTrue(policy.snapshot(LOCAL).getYieldedToPeer());
    }
}
