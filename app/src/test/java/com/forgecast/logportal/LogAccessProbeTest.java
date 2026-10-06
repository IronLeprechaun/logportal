package com.forgecast.logportal;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

public class LogAccessProbeTest {
    private static final int ME = 10196;

    // Real `logcat -d -v threadtime -v uid` lines captured on the API 34 emulator.
    private static final String MINE =
        "10-06 02:03:36.708 10196  3646  3746 D TrafficStats: tagSocket(117) with statsTag=0xffffffff";
    private static final String SYSTEM =
        "10-06 02:03:36.903  1000   543   881 W BatteryExternalStatsWorker: error reading Bluetooth stats: 11";
    private static final String ROOT =
        "10-06 02:03:36.922  root   358   400 I netd    : tetherGetStats() -> {[]} <0.98ms>";

    @Test
    public void linesFromOtherUidsMeanAccessIsGranted() {
        assertEquals(CaptureHealth.Access.GRANTED,
            LogAccessProbe.classify(Arrays.asList("--------- beginning of main", MINE, SYSTEM), ME));
    }

    @Test
    public void namedUidCountsAsAnotherUid() {
        assertEquals(CaptureHealth.Access.GRANTED,
            LogAccessProbe.classify(Arrays.asList(MINE, ROOT), ME));
    }

    @Test
    public void onlyOwnLinesMeansBlind() {
        // What logd hands an app whose log access was declined: its own lines and nothing else.
        assertEquals(CaptureHealth.Access.BLIND,
            LogAccessProbe.classify(Arrays.asList("--------- beginning of main", MINE, MINE), ME));
    }

    @Test
    public void noLinesAtAllMeansBlind() {
        assertEquals(CaptureHealth.Access.BLIND,
            LogAccessProbe.classify(Collections.singletonList("--------- beginning of main"), ME));
    }

    @Test
    public void unparseableOutputIsUnknownNotGranted() {
        assertEquals(CaptureHealth.Access.UNKNOWN,
            LogAccessProbe.classify(Arrays.asList("logcat: Unknown -v format 'uid'", "garbage"), ME));
    }
}
