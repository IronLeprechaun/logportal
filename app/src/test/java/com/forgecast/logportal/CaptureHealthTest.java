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
        return in;
    }

    @Test
    public void aliveRunnerThatStoredLinesIsCapturing() {
        assertEquals(CaptureHealth.State.CAPTURING,
            CaptureHealth.stateOf(runner("a", true, 12), CaptureHealth.Access.GRANTED));
    }

    @Test
    public void aliveRunnerWithNoLinesYetIsQuiet() {
        assertEquals(CaptureHealth.State.QUIET,
            CaptureHealth.stateOf(runner("a", true, 0), CaptureHealth.Access.GRANTED));
    }

    @Test
    public void runnerWhoseProcessEndedIsStoppedNotCapturing() {
        // The bug: a dead runner stayed in the map and counted as running forever.
        assertEquals(CaptureHealth.State.STOPPED,
            CaptureHealth.stateOf(runner("a", false, 500), CaptureHealth.Access.GRANTED));
    }

    @Test
    public void packageThatCannotBeResolvedIsDormant() {
        CaptureHealth.Input in = new CaptureHealth.Input("gone", true);
        in.dormant = true;
        assertEquals(CaptureHealth.State.DORMANT,
            CaptureHealth.stateOf(in, CaptureHealth.Access.GRANTED));
    }

    @Test
    public void aliveRunnerWithoutLogAccessIsBlindEvenIfItStoredLines() {
        // After a reboot the runner is alive but logd only hands it LogPortal's own lines.
        assertEquals(CaptureHealth.State.BLIND,
            CaptureHealth.stateOf(runner("a", true, 3), CaptureHealth.Access.BLIND));
    }

    @Test
    public void unknownAccessDoesNotHideAHealthyRunner() {
        assertEquals(CaptureHealth.State.CAPTURING,
            CaptureHealth.stateOf(runner("a", true, 3), CaptureHealth.Access.UNKNOWN));
    }

    @Test
    public void disabledConfigIsDisabled() {
        CaptureHealth.Input in = new CaptureHealth.Input("off", false);
        assertEquals(CaptureHealth.State.DISABLED,
            CaptureHealth.stateOf(in, CaptureHealth.Access.GRANTED));
    }

    @Test
    public void enabledConfigWithNoRunnerAndNotDormantIsStopped() {
        CaptureHealth.Input in = new CaptureHealth.Input("a", true);
        assertEquals(CaptureHealth.State.STOPPED,
            CaptureHealth.stateOf(in, CaptureHealth.Access.GRANTED));
    }

    @Test
    public void summaryCountsCapturingAndQuietOutOfEnabled() {
        CaptureHealth.Summary s = CaptureHealth.summarize(Arrays.asList(
            runner("a", true, 5), runner("b", true, 0), runner("c", false, 9),
            new CaptureHealth.Input("off", false)), CaptureHealth.Access.GRANTED);
        assertEquals(2, s.healthy);
        assertEquals(3, s.enabled);
        assertEquals("Capturing 2 of 3", s.headline);
        assertEquals(false, s.allHealthy);
    }

    @Test
    public void summaryAllHealthy() {
        CaptureHealth.Summary s = CaptureHealth.summarize(Arrays.asList(
            runner("a", true, 5), runner("b", true, 1)), CaptureHealth.Access.GRANTED);
        assertEquals("Capturing 2 of 2", s.headline);
        assertEquals(true, s.allHealthy);
    }

    @Test
    public void summaryWhenNothingCapturesSaysStopped() {
        CaptureHealth.Summary s = CaptureHealth.summarize(Arrays.asList(
            runner("a", false, 5)), CaptureHealth.Access.GRANTED);
        assertEquals("Capture stopped", s.headline);
    }

    @Test
    public void summaryWhenBlindSaysSo() {
        CaptureHealth.Summary s = CaptureHealth.summarize(Arrays.asList(
            runner("a", true, 0), runner("b", true, 0)), CaptureHealth.Access.BLIND);
        assertEquals(0, s.healthy);
        assertEquals(true, s.blind);
        assertEquals("Blind: log access not granted", s.headline);
    }

    @Test
    public void summaryWithNoEnabledConfigs() {
        CaptureHealth.Summary s = CaptureHealth.summarize(
            Collections.singletonList(new CaptureHealth.Input("off", false)),
            CaptureHealth.Access.GRANTED);
        assertEquals("No configs enabled", s.headline);
        assertEquals(true, s.allHealthy);
    }
}
