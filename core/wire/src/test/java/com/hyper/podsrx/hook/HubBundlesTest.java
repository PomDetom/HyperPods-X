package com.hyper.podsrx.hook;

import static org.junit.Assert.*;

import android.os.Binder;
import android.os.Bundle;
import android.os.Parcel;
import com.hyper.podsrx.protocol.Battery;
import com.hyper.podsrx.protocol.Reading;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class HubBundlesTest {
    /** Crosses a real parcel, as a transaction does. */
    private static Bundle parcel(Bundle in) {
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeBundle(in);
            parcel.setDataPosition(0);
            Bundle out = parcel.readBundle(HubBundlesTest.class.getClassLoader());
            assertNotNull(out);
            return out;
        } finally {
            parcel.recycle();
        }
    }

    private static Map<Integer, Reading> readings() {
        Map<Integer, Reading> readings = new LinkedHashMap<>();
        readings.put(4, new Reading(83, true, true, 1234L, true));
        readings.put(8, new Reading(null, false, false, 99L, false));
        return readings;
    }

    @Test public void readingsSurviveTheTrip() {
        assertEquals(readings(), HubBundles.readings(parcel(HubBundles.readings(readings()))));
    }

    @Test public void aliasRequestCarriesTheTargetAndUnicodeName() {
        HubBundles.Alias alias = new HubBundles.Alias("AA:BB:CC:DD:EE:FF", "测试 AirPods");
        HubBundles.Alias read = HubBundles.Alias.from(parcel(alias.toBundle()));
        assertEquals(alias.address, read.address);
        assertEquals(alias.name, read.name);

        HubBundles.Alias missing = HubBundles.Alias.from(new Bundle());
        assertEquals("", missing.address);
        assertEquals("", missing.name);
    }

    @Test public void batteriesKeepUnknownLevelsAndDisconnects() {
        List<Battery> batteries = List.of(new Battery(4, 90, false, true), new Battery(8, null, false, false));
        assertEquals(batteries, HubBundles.batteries(parcel(HubBundles.batteries(batteries))));
    }

    @Test public void controlSurvivesTheTrip() {
        Map<Integer, int[]> controls = new LinkedHashMap<>();
        controls.put(0x0d, new int[] {2});
        controls.put(0x34, new int[] {1, 0});
        HubBundles.Control control = new HubBundles.Control(true, "A3064", "AirPods", "8A356",
            List.of(new Battery(2, 70, true, true)), controls, true, 5000L, true, true, false, true, 2);
        HubBundles.Control read = HubBundles.Control.from(parcel(control.toBundle()));
        assertTrue(read.connected);
        assertEquals("A3064", read.model);
        assertEquals("8A356", read.firmware);
        assertEquals(control.batteries, read.batteries);
        assertEquals(2, read.control(0x0d, 0));
        assertArrayEquals(new int[] {1, 0}, read.controls.get(0x34));
        assertEquals(7, read.control(0x0a, 7));
        assertTrue(read.ancPending);
        assertEquals(5000L, read.refreshUntil);
        assertTrue(read.spatialEnabled);
        assertFalse(read.spatialAvailable);
        assertTrue(read.spatialPending);
        assertEquals(2, read.wearCount);
    }

    @Test public void stateSurvivesTheTrip() {
        HubBundles.State state = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            0x2720, "A3065", HubBundles.Control.DISCONNECTED, true, true, HubBundles.SCAN_IDLE, 10, 8, 6, 4, 777L);
        HubBundles.State read = HubBundles.State.from(parcel(state.toBundle()));
        assertEquals(state.address, read.address);
        assertEquals(readings(), read.readings);
        assertEquals(HubBundles.LID_OPEN, read.lid);
        assertEquals(0x2720, read.product);
        assertEquals("A3065", read.model);
        assertTrue(read.appAlive);
        assertFalse(read.controlAlive());
        assertTrue(read.replaceSystemPopup);
        assertEquals(HubBundles.SCAN_IDLE, read.scanMode);
        assertEquals(10, read.broadcasts);
        assertEquals(4, read.matches);
        assertEquals(777L, read.started);
    }

    @Test public void stateModelFallsBackToControlModelAndTracksChanges() {
        HubBundles.Control control = new HubBundles.Control(true, "A3441", "AirPods", "90",
            List.of(), Map.of(), false, 0L, true, false, false, false, 0);
        HubBundles.State fromControl = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, control, true, false, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 5L);
        assertEquals("A3441", fromControl.model);
        assertEquals("A3441", HubBundles.State.from(parcel(fromControl.toBundle())).model);

        HubBundles.State offline = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", HubBundles.Control.DISCONNECTED, false, false, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 5L);
        HubBundles.State unknown = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "", HubBundles.Control.DISCONNECTED, false, false, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 5L);
        assertFalse(offline.sameContent(unknown));
    }

    @Test public void hostModeAndHostOwnedStateSurviveTheTrip() {
        HubBundles.HostMode mode = HubBundles.HostMode.from(parcel(new HubBundles.HostMode(true, "AA:BB:CC:DD:EE:FF").toBundle()));
        assertTrue(mode.enabled);
        assertEquals("AA:BB:CC:DD:EE:FF", mode.address);

        HubBundles.Control connected = new HubBundles.Control(true, "A3441", "AirPods", "90",
            List.of(), Map.of(0x0d, new int[] {2}), false, 0L, true, false, false, false, 2);
        HubBundles.State hostState = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 7L, new int[] {1, 50, 50, 50},
            true, HubBundles.SCAN_LIVE, 2, 2, 2, 2, 99L);
        HubBundles.State read = HubBundles.State.from(parcel(hostState.toBundle()));
        assertTrue(read.hostOwned);
        assertFalse(read.appAlive);
        assertTrue(read.controlAlive());
        assertEquals(7L, read.sessionGeneration);
        assertArrayEquals(new int[] {1, 50, 50, 50}, read.equalizer);

        HubBundles.State nextGen = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 8L, new int[] {1, 50, 50, 50},
            true, HubBundles.SCAN_LIVE, 2, 2, 2, 2, 99L);
        assertFalse(read.sameContent(nextGen));
    }

    @Test public void commandRequestResultAndPendingSurviveTheTrip() {
        HubBundles.CommandRequest req = HubBundles.CommandRequest.from(parcel(
            new HubBundles.CommandRequest("AA:BB:CC:DD:EE:FF", 4L, 0x0d, new int[] {3}).toBundle()));
        assertEquals("AA:BB:CC:DD:EE:FF", req.address);
        assertEquals(4L, req.sessionGeneration);
        assertEquals(0x0d, req.id);
        assertArrayEquals(new int[] {3}, req.values);

        HubBundles.CommandResult res = HubBundles.CommandResult.from(parcel(
            new HubBundles.CommandResult(HubBundles.CommandResult.REJECTED, 0x0d, 19L, 4L,
                HubBundles.CommandResult.REASON_OFF_MODE_DISABLED).toBundle()));
        assertEquals(HubBundles.CommandResult.REJECTED, res.status);
        assertEquals(0x0d, res.id);
        assertEquals(19L, res.token);
        assertEquals(4L, res.sessionGeneration);
        assertEquals(HubBundles.CommandResult.REASON_OFF_MODE_DISABLED, res.reason);

        HubBundles.Control connected = new HubBundles.Control(true, "A3441", "AirPods", "90",
            List.of(), Map.of(0x0d, new int[] {2}), true, 0L, true, false, false, false, 2);
        HubBundles.State withPending = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 4L, null, new int[] {0x0d},
            true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        HubBundles.State withoutPending = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 4L, null, new int[0],
            true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        assertArrayEquals(new int[] {0x0d}, HubBundles.State.from(parcel(withPending.toBundle())).pending);
        assertFalse(withPending.sameContent(withoutPending));
    }

    @Test public void pendingValuesAdaptiveTargetAndMultiByteCommandsSurviveTheTrip() {
        HubBundles.CommandRequest eqReq = HubBundles.CommandRequest.from(parcel(
            new HubBundles.CommandRequest("AA:BB:CC:DD:EE:FF", 5L, 256, new int[] {2, 20, 50, 80}).toBundle()));
        assertEquals(256, eqReq.id);
        assertArrayEquals(new int[] {2, 20, 50, 80}, eqReq.values);

        HubBundles.CommandRequest callReq = HubBundles.CommandRequest.from(parcel(
            new HubBundles.CommandRequest("AA:BB:CC:DD:EE:FF", 5L, 0x24, new int[] {1, 2, 3, 4}).toBundle()));
        assertEquals(0x24, callReq.id);
        assertArrayEquals(new int[] {1, 2, 3, 4}, callReq.values);

        for (String reason : List.of(
                HubBundles.CommandResult.REASON_ADAPTIVE_NOT_READY,
                HubBundles.CommandResult.REASON_MODE_WHILE_ADAPTIVE,
                HubBundles.CommandResult.REASON_NOT_ADAPTIVE)) {
            HubBundles.CommandResult res = HubBundles.CommandResult.from(parcel(
                new HubBundles.CommandResult(HubBundles.CommandResult.REJECTED, 0x2e, 11L, 5L, reason).toBundle()));
            assertEquals(reason, res.reason);
        }

        HubBundles.Control connected = new HubBundles.Control(true, "A3441", "AirPods", "90",
            List.of(), Map.of(0x0d, new int[] {4}, 0x2e, new int[] {50}), false, 0L, true, false, false, false, 2);
        Map<Integer, Integer> pendingVals = new LinkedHashMap<>();
        pendingVals.put(0x1f, 65);
        HubBundles.State state = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 5L, new int[] {2, 20, 50, 80}, new int[] {0x1f},
            pendingVals, 73, true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        HubBundles.State read = HubBundles.State.from(parcel(state.toBundle()));
        assertEquals(73, read.adaptiveTarget);
        assertEquals(Integer.valueOf(65), read.pendingValues.get(0x1f));

        HubBundles.State changedTarget = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 5L, new int[] {2, 20, 50, 80}, new int[] {0x1f},
            pendingVals, 80, true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        assertFalse(read.sameContent(changedTarget));

        Map<Integer, Integer> otherVals = new LinkedHashMap<>();
        otherVals.put(0x1f, 70);
        HubBundles.State changedPendingVal = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 5L, new int[] {2, 20, 50, 80}, new int[] {0x1f},
            otherVals, 73, true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        assertFalse(read.sameContent(changedPendingVal));
    }

    @Test public void earDetectionStateAndRequestSurviveTheTrip() {
        Bundle req = parcel(HubBundles.earAutomationRequest(true));
        assertTrue(req.getBoolean("enabled"));

        HubBundles.Control connected = new HubBundles.Control(true, "A3441", "AirPods", "90",
            List.of(), Map.of(0x0d, new int[] {2}), false, 0L, true, false, false, false, 1);
        HubBundles.State state = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 6L, null, new int[0], Map.of(), -1,
            0, 1, HubBundles.EAR_STATUS_READY, true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        HubBundles.State read = HubBundles.State.from(parcel(state.toBundle()));
        assertEquals(0, read.wearPrimary);
        assertEquals(1, read.wearSecondary);
        assertEquals(HubBundles.EAR_STATUS_READY, read.earDetectionStatus);

        HubBundles.State changedStatus = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 6L, null, new int[0], Map.of(), -1,
            0, 1, HubBundles.EAR_STATUS_WRONG_ROUTE, true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        assertFalse(read.sameContent(changedStatus));

        HubBundles.State changedWear = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 6L, null, new int[0], Map.of(), -1,
            0, 0, HubBundles.EAR_STATUS_READY, true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        assertFalse(read.sameContent(changedWear));
    }

    @Test public void conversationSnapshotSurvivesTheTrip() {
        HubBundles.Conversation conv = new HubBundles.Conversation(
            true, true, 2, 0, 1, 2, 12L, 3L, 2L, "active", "submitted");
        HubBundles.Control connected = new HubBundles.Control(true, "A3441", "AirPods", "90",
            List.of(), Map.of(0x28, new int[] {1}), false, 0L, true, false, false, false, 2);
        HubBundles.State state = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 7L, null, new int[0], Map.of(), -1,
            0, 0, HubBundles.EAR_STATUS_READY, conv, true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        HubBundles.State read = HubBundles.State.from(parcel(state.toBundle()));
        assertTrue(read.conversation.active);
        assertTrue(read.conversation.ducking);
        assertEquals(2, read.conversation.players);
        assertEquals(0, read.conversation.audioSource);
        assertEquals(1, read.conversation.subtype);
        assertEquals(2, read.conversation.rawStatus);
        assertEquals(12L, read.conversation.events);
        assertEquals(3L, read.conversation.starts);
        assertEquals(2L, read.conversation.ends);
        assertEquals("active", read.conversation.mediaPhase);
        assertEquals("submitted", read.conversation.mediaStatus);

        HubBundles.State idle = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 7L, null, new int[0], Map.of(), -1,
            0, 0, HubBundles.EAR_STATUS_READY, HubBundles.Conversation.IDLE, true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        assertFalse(read.sameContent(idle));
    }

    @Test public void helloCarriesTheCallbackBinder() {
        Binder callback = new Binder();
        HubBundles.Hello read = HubBundles.Hello.from(parcel(
            new HubBundles.Hello(HubWire.VERSION, callback, "AA:BB:CC:DD:EE:FF", null).toBundle()));
        assertEquals(HubWire.VERSION, read.version);
        assertSame(callback, read.callback);
        assertEquals("AA:BB:CC:DD:EE:FF", read.address);
    }

    @Test public void lidPopupResultsSurviveTheTrip() {
        for (int popup : new int[] {HubBundles.LID_POPUP_SILENT, HubBundles.LID_POPUP_NATIVE,
                HubBundles.LID_POPUP_NOTIFICATION}) {
            Bundle read = parcel(HubBundles.lid(HubBundles.LID_EVENT_OPENED, popup));
            assertEquals(HubBundles.LID_EVENT_OPENED, read.getInt("event"));
            assertEquals(popup, HubBundles.lidPopup(read));
            assertEquals(popup == HubBundles.LID_POPUP_NATIVE, read.getBoolean("nativeShown"));
        }
    }

    @Test public void oldLidCallbackCannotAuthorizeADesktopCard() {
        Bundle legacy = new Bundle();
        legacy.putInt("event", HubBundles.LID_EVENT_OPENED);
        assertEquals(HubBundles.LID_POPUP_SILENT, HubBundles.lidPopup(parcel(legacy)));
        legacy.putBoolean("nativeShown", true);
        assertEquals(HubBundles.LID_POPUP_NATIVE, HubBundles.lidPopup(parcel(legacy)));
        legacy.putInt("popup", -1);
        assertEquals(HubBundles.LID_POPUP_SILENT, HubBundles.lidPopup(parcel(legacy)));
    }

    @Test public void refreshTimesAreNotAChange() {
        Map<Integer, Reading> later = new LinkedHashMap<>();
        later.put(4, new Reading(83, true, true, 9999L, true));
        later.put(8, new Reading(null, false, false, 5L, false));
        HubBundles.State one = new HubBundles.State("AA", readings(), HubBundles.LID_OPEN, -1,
            HubBundles.Control.DISCONNECTED, true, false, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 5L);
        HubBundles.State two = new HubBundles.State("AA", later, HubBundles.LID_OPEN, -1,
            HubBundles.Control.DISCONNECTED, true, false, HubBundles.SCAN_LIVE, 9, 9, 9, 9, 5L);
        // Diagnostic counters change with every advertisement and are pulled, not announced.
        assertTrue(one.sameContent(two));
        later.put(4, new Reading(82, true, true, 9999L, true));
        HubBundles.State three = new HubBundles.State("AA", later, HubBundles.LID_OPEN, -1,
            HubBundles.Control.DISCONNECTED, true, false, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 5L);
        assertFalse(one.sameContent(three));
    }

    @Test public void controlComparesPanelValuesByContent() {
        Map<Integer, int[]> a = new LinkedHashMap<>(), b = new LinkedHashMap<>();
        a.put(0x0d, new int[] {2});
        b.put(0x0d, new int[] {2});
        HubBundles.Control one = new HubBundles.Control(true, "m", "n", "f", List.of(), a, false, 0, false, false, false, false, 2);
        HubBundles.Control two = new HubBundles.Control(true, "m", "n", "f", List.of(), b, false, 0, false, false, false, false, 2);
        assertTrue(one.sameContent(two));
        b.put(0x0d, new int[] {3});
        HubBundles.Control three = new HubBundles.Control(true, "m", "n", "f", List.of(), b, false, 0, false, false, false, false, 2);
        assertFalse(one.sameContent(three));
    }

    @Test public void missingPayloadsReadAsDefaults() {
        assertSame(HubBundles.State.EMPTY, HubBundles.State.from(null));
        assertSame(HubBundles.Control.DISCONNECTED, HubBundles.Control.from(null));
        HubBundles.State empty = HubBundles.State.from(new Bundle());
        assertEquals(HubBundles.LID_UNKNOWN, empty.lid);
        assertEquals(-1, empty.product);
        assertEquals(-1, empty.control.wearCount);
        assertTrue(HubBundles.batteries(new Bundle()).isEmpty());
        assertSame(HubBundles.Spatial.IDLE, HubBundles.Spatial.from(null));
    }

    @Test public void spatialSnapshotAndRequestSurviveTheTrip() {
        HubBundles.Spatial spatial = new HubBundles.Spatial(
            true, true, true, true, true, true, false, -1, -1, false, true, "Fixed spatial audio enabled");
        HubBundles.State state = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            0x2720, "A3065", HubBundles.Control.DISCONNECTED, true, true, 9L, null,
            new int[0], Map.of(), -1, 0, 0, HubBundles.EAR_STATUS_READY,
            HubBundles.Conversation.IDLE, spatial, true, HubBundles.SCAN_IDLE, 1, 1, 1, 1, 777L);
        HubBundles.State read = HubBundles.State.from(parcel(state.toBundle()));
        assertTrue(spatial.sameContent(read.spatial));
        assertTrue(read.spatial.capable);
        assertTrue(read.spatial.compatible);
        assertTrue(read.spatial.bridge);
        assertTrue(read.spatial.pending);
        assertEquals("Fixed spatial audio enabled", read.spatial.status);
    }

    @Test public void headTrackingSnapshotAndActionsSurviveTheTrip() {
        Bundle actionReq = parcel(HubBundles.spatialActionRequest(HubBundles.SPATIAL_ACTION_HEAD_TRACKING));
        assertEquals(HubBundles.SPATIAL_ACTION_HEAD_TRACKING, actionReq.getInt("action"));

        double[] matrix = new double[] {1, 0, 0, 0, 1, 0, 0, 0, 1};
        Bundle syncReq = parcel(HubBundles.calibrationSyncRequest("AA:BB:CC:DD:EE:FF", "A3441", "90.1", matrix));
        assertEquals(HubBundles.SPATIAL_ACTION_SYNC_CALIBRATION, syncReq.getInt("action"));
        assertEquals("A3441", syncReq.getString("model"));
        assertEquals("90.1", syncReq.getString("firmware"));
        assertArrayEquals(matrix, syncReq.getDoubleArray("matrix"), 1e-9);

        HubBundles.Spatial one = new HubBundles.Spatial(
            true, true, true, true, true, true, true, 1, 1, true, false, "Tracking",
            true, false, false, 3, false, true, true, false, false,
            HubBundles.SPATIAL_NOTICE_RECENTERED, "", 100, 50, 50);
        HubBundles.Spatial two = new HubBundles.Spatial(
            true, true, true, true, true, true, true, 1, 1, true, false, "Tracking",
            true, false, false, 3, false, true, true, false, false,
            HubBundles.SPATIAL_NOTICE_RECENTERED, "", 999, 888, 49);
        assertTrue(one.sameContent(two));

        HubBundles.Spatial read = HubBundles.Spatial.from(parcel(two.toBundle()));
        assertTrue(one.sameContent(read));
        assertTrue(read.calibrated);
        assertTrue(read.motionActive);
        assertTrue(read.trackingRequested);
        assertEquals(3, read.calibrationStep);
        assertEquals(HubBundles.SPATIAL_NOTICE_RECENTERED, read.noticeCode);
        assertEquals(999, read.packets);
        assertEquals(888, read.poses);
        assertEquals(49, read.rate);
    }

    @Test public void presentationAliveTracksConnectedAndBoundedReadbackLease() {
        HubBundles.Control connected = new HubBundles.Control(true, "A3441", "AirPods", "90",
            List.of(), Map.of(0x0d, new int[] {2}), false, 0L, false, false, false, false, 2);
        HubBundles.State liveState = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", connected, false, true, 7L, null, true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        assertTrue(liveState.controlAlive());
        assertTrue(liveState.presentationAlive(1_000L));

        HubBundles.Control readback = new HubBundles.Control(false, "A3441", "AirPods", "90",
            List.of(), Map.of(0x0d, new int[] {2}), false, 6_000L, true, false, false, false, 2);
        HubBundles.State leaseState = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", readback, false, true, 7L, null, true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        assertFalse(leaseState.controlAlive());
        assertTrue(leaseState.presentationAlive(2_000L));
        assertTrue(leaseState.presentationAlive(5_999L));
        assertFalse(leaseState.presentationAlive(6_000L));
        assertFalse(leaseState.presentationAlive(999L));

        HubBundles.Control noRoute = new HubBundles.Control(false, "A3441", "AirPods", "90",
            List.of(), Map.of(0x0d, new int[] {2}), false, 6_000L, false, false, false, false, 2);
        HubBundles.State noRouteState = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", noRoute, false, true, 7L, null, true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        assertFalse(noRouteState.presentationAlive(2_000L));

        HubBundles.State unownedState = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            -1, "A3441", readback, false, false, 7L, null, true, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 9L);
        assertFalse(unownedState.presentationAlive(2_000L));
    }
}
