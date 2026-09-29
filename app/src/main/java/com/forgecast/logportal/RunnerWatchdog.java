package com.forgecast.logportal;

import java.util.HashMap;
import java.util.Map;

/**
 * Restart policy for dead logcat runners. Pure Java so it can be unit tested.
 *
 * A runner that dies is restarted on the next check. If the restarted runner
 * dies again quickly, the next restart waits BASE_BACKOFF_MS, then double that,
 * up to MAX_BACKOFF_MS. A runner that stayed up for HEALTHY_RUN_MS before dying
 * starts over with no backoff.
 */
public class RunnerWatchdog {
    public static final long CHECK_INTERVAL_MS = 30 * 1000;
    public static final long BASE_BACKOFF_MS = 30 * 1000;
    public static final long MAX_BACKOFF_MS = 10 * 60 * 1000;
    public static final long HEALTHY_RUN_MS = 5 * 60 * 1000;

    /** Consecutive quick restarts per runner key. */
    private final Map<String, Integer> restarts = new HashMap<>();
    /** Earliest time the next restart is allowed, per runner key. */
    private final Map<String, Long> nextAllowedAt = new HashMap<>();

    /**
     * @param ranForMs how long the dead runner ran, launch to death
     * @param now      the time of this check
     */
    public synchronized boolean shouldRestart(String key, long ranForMs, long now) {
        if (ranForMs >= HEALTHY_RUN_MS) forget(key);
        Long allowed = nextAllowedAt.get(key);
        return allowed == null || now >= allowed;
    }

    public synchronized void recordRestart(String key, long now) {
        int n = restarts.getOrDefault(key, 0) + 1;
        restarts.put(key, n);
        nextAllowedAt.put(key, now + backoffFor(n));
    }

    /** Backoff that applies before the next restart of this runner, 0 if none. */
    public synchronized long currentBackoffMs(String key) {
        Integer n = restarts.get(key);
        return n == null ? 0 : backoffFor(n);
    }

    public synchronized void forget(String key) {
        restarts.remove(key);
        nextAllowedAt.remove(key);
    }

    private static long backoffFor(int restartCount) {
        long delay = BASE_BACKOFF_MS;
        for (int i = 1; i < restartCount && delay < MAX_BACKOFF_MS; i++) delay *= 2;
        return Math.min(delay, MAX_BACKOFF_MS);
    }
}
