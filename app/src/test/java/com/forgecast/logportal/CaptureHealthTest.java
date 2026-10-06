package com.forgecast.logportal;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

public class CaptureHealthTest {
    private static CaptureHealth.Input runner(String name, boolean alive, long lines) {
        CaptureHealth.Input in = new CaptureHealth.Input(name, true);
        in.hasRunner = true;
        in.runnerAlive = alive;
        in.linesSinceStart = lines;
        in.access = CaptureHealth.Access.GRANTED;
        return in;
    }

    private static CaptureHealth.Input blind(CaptureHealth.Input in) {
        in.access = CaptureHealth.Access.BLIND;
        return in;
    }

    @Test
    public void aliveRunnerThatStoredLinesIsCapturing() {
        assertEquals(CaptureHealth.State.CAPTURING,
            CaptureHealth.stateOf(runner("a", true, 12)));
    }

    @Test
    public void aliveRunnerWithNoLinesYetIsQuiet() {
        assertEquals(CaptureHealth.State.QUIET,
            CaptureHealth.stateOf(runner("a", true, 0)));
    }

    @Test
    public void runnerWhoseProcessEndedIsStoppedNotCapturing() {
        // The bug: a dead runner stayed in the map and counted as running forever.
        assertEquals(CaptureHealth.State.STOPPED,
            CaptureHealth.stateOf(runner("a", false, 500)));
    }

    @Test
    public void packageThatCannotBeResolvedIsDormant() {
        CaptureHealth.Input in = new CaptureHealth.Input("gone", true);
        in.dormant = true;
        assertEquals(CaptureHealth.State.DORMANT,
            CaptureHealth.stateOf(in));
    }

    @Test
    public void aliveRunnerWithoutLogAccessIsBlindEvenIfItStoredLines() {
        // After a reboot the runner is alive but logd only hands it LogPortal's own lines.
        assertEquals(CaptureHealth.State.BLIND,
            CaptureHealth.stateOf(blind(runner("a", true, 3))));
    }

    @Test
    public void unknownAccessDoesNotHideAHealthyRunner() {
        CaptureHealth.Input in = runner("a", true, 3);
        in.access = CaptureHealth.Access.UNKNOWN;
        assertEquals(CaptureHealth.State.CAPTURING, CaptureHealth.stateOf(in));
    }

    @Test
    public void disabledConfigIsDisabled() {
        CaptureHealth.Input in = new CaptureHealth.Input("off", false);
        assertEquals(CaptureHealth.State.DISABLED,
            CaptureHealth.stateOf(in));
    }

    @Test
    public void enabledConfigWithNoRunnerAndNotDormantIsStopped() {
        CaptureHealth.Input in = new CaptureHealth.Input("a", true);
        assertEquals(CaptureHealth.State.STOPPED,
            CaptureHealth.stateOf(in));
    }

    @Test
    public void summaryCountsCapturingAndQuietOutOfEnabled() {
        CaptureHealth.Summary s = CaptureHealth.summarize(Arrays.asList(
            runner("a", true, 5), runner("b", true, 0), runner("c", false, 9),
            new CaptureHealth.Input("off", false)));
        assertEquals(2, s.healthy);
        assertEquals(3, s.enabled);
        assertEquals("Capturing 2 of 3", s.headline);
        assertEquals(false, s.allHealthy);
    }

    @Test
    public void summaryAllHealthy() {
        CaptureHealth.Summary s = CaptureHealth.summarize(Arrays.asList(
            runner("a", true, 5), runner("b", true, 1)));
        assertEquals("Capturing 2 of 2", s.headline);
        assertEquals(true, s.allHealthy);
    }

    @Test
    public void summaryWhenNothingCapturesSaysStopped() {
        CaptureHealth.Summary s = CaptureHealth.summarize(Arrays.asList(
            runner("a", false, 5)));
        assertEquals("Capture stopped", s.headline);
    }

    @Test
    public void summaryWhenBlindSaysSo() {
        CaptureHealth.Summary s = CaptureHealth.summarize(Arrays.asList(
            blind(runner("a", true, 0)), blind(runner("b", true, 0))));
        assertEquals(0, s.healthy);
        assertEquals(true, s.blind);
        assertEquals("Blind: log access not granted", s.headline);
    }

    @Test
    public void oneBlindRunnerAmongHealthyOnesStillFlagsBlind() {
        // Access is decided per logcat reader: a runner the watchdog relaunched in the
        // background is blind while one launched with the app on screen keeps access.
        CaptureHealth.Summary s = CaptureHealth.summarize(Arrays.asList(
            runner("a", true, 5), blind(runner("b", true, 0))));
        assertEquals(1, s.healthy);
        assertEquals(true, s.blind);
        assertEquals("Blind: log access not granted", s.headline);
    }

    @Test
    public void summaryWithNoEnabledConfigs() {
        CaptureHealth.Summary s = CaptureHealth.summarize(
            Collections.singletonList(new CaptureHealth.Input("off", false)));
        assertEquals("No configs enabled", s.headline);
        assertEquals(true, s.allHealthy);
    }
}
