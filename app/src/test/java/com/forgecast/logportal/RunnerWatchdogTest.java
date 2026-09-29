package com.forgecast.logportal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RunnerWatchdogTest {
    private static final long SEC = 1000;
    private static final long MIN = 60 * SEC;
    /** A runner that died almost as soon as it started. */
    private static final long QUICK = 2 * SEC;

    @Test
    public void firstDeathRestartsOnTheNextCheck() {
        RunnerWatchdog w = new RunnerWatchdog();
        assertTrue(w.shouldRestart("pkg", QUICK, 10 * SEC));
    }

    @Test
    public void quickRepeatDeathsBackOffAndDouble() {
        RunnerWatchdog w = new RunnerWatchdog();
        long now = 10 * SEC;
        assertTrue(w.shouldRestart("pkg", QUICK, now));
        w.recordRestart("pkg", now);

        // Dies again straight away: must wait the base backoff.
        assertFalse(w.shouldRestart("pkg", QUICK, now + 29 * SEC));
        assertTrue(w.shouldRestart("pkg", QUICK, now + 30 * SEC));
        now += 30 * SEC;
        w.recordRestart("pkg", now);

        // Second quick death: backoff doubles to 60 s.
        assertFalse(w.shouldRestart("pkg", QUICK, now + 59 * SEC));
        assertTrue(w.shouldRestart("pkg", QUICK, now + 60 * SEC));
    }

    @Test
    public void backoffIsCappedAtTenMinutes() {
        RunnerWatchdog w = new RunnerWatchdog();
        long now = 0;
        for (int i = 0; i < 20; i++) {
            now += RunnerWatchdog.MAX_BACKOFF_MS;
            w.recordRestart("pkg", now);
        }
        assertEquals(RunnerWatchdog.MAX_BACKOFF_MS, w.currentBackoffMs("pkg"));
        assertFalse(w.shouldRestart("pkg", QUICK, now + RunnerWatchdog.MAX_BACKOFF_MS - 1));
        assertTrue(w.shouldRestart("pkg", QUICK, now + RunnerWatchdog.MAX_BACKOFF_MS));
    }

    @Test
    public void aRunnerThatLivedFiveMinutesResetsTheBackoff() {
        RunnerWatchdog w = new RunnerWatchdog();
        long now = 0;
        for (int i = 0; i < 5; i++) {
            now += 20 * MIN;
            w.recordRestart("pkg", now);
        }
        // Ran healthy for 5 minutes, then died: restart now, no backoff carried over.
        long diedAt = now + 5 * MIN;
        assertTrue(w.shouldRestart("pkg", 5 * MIN, diedAt));
        w.recordRestart("pkg", diedAt);
        assertEquals(RunnerWatchdog.BASE_BACKOFF_MS, w.currentBackoffMs("pkg"));
    }

    @Test
    public void waitingOutTheBackoffDoesNotCountAsHealthy() {
        RunnerWatchdog w = new RunnerWatchdog();
        for (int i = 0; i < 3; i++) w.recordRestart("pkg", 0);
        // Checked long after the restart, but the runner itself only lived 2 s.
        long before = w.currentBackoffMs("pkg");
        w.shouldRestart("pkg", QUICK, 30 * MIN);
        assertEquals(before, w.currentBackoffMs("pkg"));
    }

    @Test
    public void runnersBackOffIndependently() {
        RunnerWatchdog w = new RunnerWatchdog();
        w.recordRestart("a", 0);
        assertFalse(w.shouldRestart("a", QUICK, 1 * SEC));
        assertTrue(w.shouldRestart("b", QUICK, 1 * SEC));
    }

    @Test
    public void forgetClearsTheHistory() {
        RunnerWatchdog w = new RunnerWatchdog();
        w.recordRestart("pkg", 0);
        w.recordRestart("pkg", 0);
        w.forget("pkg");
        assertTrue(w.shouldRestart("pkg", QUICK, 1 * SEC));
        assertEquals(0, w.currentBackoffMs("pkg"));
    }
}
