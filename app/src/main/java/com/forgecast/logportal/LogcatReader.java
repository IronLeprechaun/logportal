package com.forgecast.logportal;

import android.content.Context;
import android.content.pm.PackageManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Captures logcat from one or more parallel logcat processes:
 *   - Tag-mode: a single process running the union of tags from all enabled
 *     tag-mode configs, with each line attributed to whichever configs own its
 *     tag.
 *   - Package-mode: one dedicated process per enabled package-mode config,
 *     running `logcat --uid=<uid>` so we capture EVERYTHING that app's process
 *     emits — native Log.d, WebView console.log, system events. Lines attribute
 *     1:1 to the owning config.
 *
 * Listens to ConfigStore changes and reconciles the running set of processes:
 * stops obsolete ones, starts new ones, leaves unchanged ones running.
 */
public class LogcatReader implements ConfigStore.OnConfigsChangedListener {
    private static final int MAX_LINE_LENGTH = 2000;
    private static final int BATCH_SIZE = 50;
    private static final long FLUSH_INTERVAL_MS = 200;

    private static final String TAG_RUNNER_KEY = "__tags__";

    private final Context context;
    private final LogDatabase db;
    private final ConfigStore configStore;

    /** Active runners keyed by either {@link #TAG_RUNNER_KEY} or a config name. */
    private final Map<String, Runner> runners = new HashMap<>();
    private final RunnerWatchdog watchdog = new RunnerWatchdog();
    private long startedAt = 0;

    /** Package configs whose package is not installed. Retried on every watchdog check. */
    private final Set<String> dormant = new HashSet<>();
    /** Lines stored per config since that config's runner last started, and when the last one landed. */
    private final Map<String, AtomicLong> linesSinceStart = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> lastLineAt = new ConcurrentHashMap<>();

    /** Last answer from the log access probe, for /status. */
    private volatile CaptureHealth.Access lastProbe = CaptureHealth.Access.UNKNOWN;
    private volatile long lastProbeAt = 0;
    private final ExecutorService probeExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean probeQueued = new AtomicBoolean(false);

    public LogcatReader(Context context, LogDatabase db, ConfigStore configStore) {
        this.context = context.getApplicationContext();
        this.db = db;
        this.configStore = configStore;
        this.configStore.addListener(this);
    }

    /** Reconcile the set of running processes against currently-enabled configs. */
    public synchronized void start(boolean clear) {
        // Compute desired set
        boolean wantTagRunner = false;
        Map<String, ConfigStore.Config> wantPackageRunners = new HashMap<>();
        for (ConfigStore.Config c : configStore.getEnabled()) {
            if (c.isPackageMode()) {
                wantPackageRunners.put(c.name, c);
            } else if (!c.tags.isEmpty()) {
                wantTagRunner = true;
            }
        }

        if (clear) {
            try { Runtime.getRuntime().exec(new String[]{"logcat", "-c"}).waitFor(); }
            catch (Exception ignored) {}
        }

        // Stop runners we no longer want (or that need to restart with new args)
        List<String> toStop = new ArrayList<>();
        for (String key : runners.keySet()) {
            if (TAG_RUNNER_KEY.equals(key)) {
                if (!wantTagRunner) toStop.add(key);
                // Always restart tag runner on reconcile — tag set may have changed
                else toStop.add(key);
            } else {
                if (!wantPackageRunners.containsKey(key)) toStop.add(key);
                // Package runner restarts only if the package changes — skip if same
                else if (!sameConfig(runners.get(key), wantPackageRunners.get(key))) toStop.add(key);
            }
        }
        for (String key : toStop) {
            stopRunner(key);
            watchdog.forget(key);
        }
        dormant.retainAll(wantPackageRunners.keySet());

        // Start needed runners
        if (wantTagRunner && !runners.containsKey(TAG_RUNNER_KEY)) {
            startTagRunner(0);
        }
        for (Map.Entry<String, ConfigStore.Config> e : wantPackageRunners.entrySet()) {
            if (!runners.containsKey(e.getKey())) {
                startPackageRunner(e.getValue(), 0);
            }
        }

        if (!runners.isEmpty()) startedAt = System.currentTimeMillis();
        probeAccess();
    }

    public synchronized void stop() {
        List<String> keys = new ArrayList<>(runners.keySet());
        for (String key : keys) {
            stopRunner(key);
            watchdog.forget(key);
        }
        dormant.clear();
        startedAt = 0;
    }

    /**
     * Relaunch the runners logd blinded. Called while LogPortal is on screen: a logcat started
     * while the app is the top activity is what lets Android show its "allow access to all
     * device logs" prompt. Restarted runners pass -T so lines already stored are not stored
     * twice.
     */
    public synchronized void restartBlind() {
        Map<String, Long> since = new HashMap<>();
        for (Map.Entry<String, Runner> e : runners.entrySet()) {
            if (e.getValue().access == CaptureHealth.Access.BLIND) {
                since.put(e.getKey(), runnerLastLineAt(e.getKey()));
            }
        }
        for (String key : since.keySet()) stopRunner(key);
        for (Map.Entry<String, Long> e : since.entrySet()) relaunch(e.getKey(), e.getValue());
        probeAccess();
    }

    /**
     * Restart any runner whose logcat process or thread has ended, subject to
     * {@link RunnerWatchdog} backoff. Called every
     * {@link RunnerWatchdog#CHECK_INTERVAL_MS} by LogcatService.
     */
    public synchronized void checkRunners(long now) {
        List<String> dead = new ArrayList<>();
        for (Map.Entry<String, Runner> e : runners.entrySet()) {
            Runner r = e.getValue();
            if (!r.runFlag.get() || !r.thread.isAlive()) dead.add(e.getKey());
        }
        for (String key : dead) {
            Runner r = runners.get(key);
            long endedAt = r.endedAt.get();
            long ranFor = (endedAt > 0 ? endedAt : now) - r.launchedAt;
            if (!watchdog.shouldRestart(key, ranFor, now)) continue;
            android.util.Log.w("LogPortal", "Runner '" + key + "' died after "
                + ranFor + " ms, restarting");
            long since = runnerLastLineAt(key);
            stopRunner(key);
            watchdog.recordRestart(key, now);
            relaunch(key, since);
        }

        // A package that was not installed may be now.
        for (ConfigStore.Config c : configStore.getEnabled()) {
            if (c.isPackageMode() && dormant.contains(c.name) && !runners.containsKey(c.name)) {
                startPackageRunner(c, 0);
            }
        }

        probeAccess();
    }

    private void relaunch(String key, long sinceMs) {
        if (TAG_RUNNER_KEY.equals(key)) {
            startTagRunner(sinceMs);
            return;
        }
        for (ConfigStore.Config c : configStore.getEnabled()) {
            if (c.isPackageMode() && c.name.equals(key)) {
                startPackageRunner(c, sinceMs);
                return;
            }
        }
    }

    /** Newest stored line across the configs a runner feeds, 0 if none. */
    private long runnerLastLineAt(String key) {
        if (!TAG_RUNNER_KEY.equals(key)) return counter(lastLineAt, key).get();
        long newest = 0;
        for (ConfigStore.Config c : configStore.getEnabled()) {
            if (!c.isPackageMode()) newest = Math.max(newest, counter(lastLineAt, c.name).get());
        }
        return newest;
    }

    private static AtomicLong counter(Map<String, AtomicLong> m, String name) {
        AtomicLong v = m.get(name);
        if (v == null) {
            m.putIfAbsent(name, new AtomicLong(0));
            v = m.get(name);
        }
        return v;
    }

    /**
     * Find out what log access logd gave the runners launched since the last probe, off the
     * main thread. Only runs when such runners exist: Android caches each decision for about a
     * minute, so probing on a timer from the background would keep re-declining and keep the
     * prompt from ever showing. A probe started together with a runner gets the same answer,
     * and while the prompt is up it waits for the same tap.
     */
    public void probeAccess() {
        if (!probeQueued.compareAndSet(false, true)) return;
        probeExecutor.execute(() -> {
            probeQueued.set(false);
            List<Runner> pending = new ArrayList<>();
            synchronized (this) {
                for (Runner r : runners.values()) {
                    if (r.access == CaptureHealth.Access.UNKNOWN) pending.add(r);
                }
            }
            if (pending.isEmpty()) return;
            CaptureHealth.Access result = LogAccessProbe.run(android.os.Process.myUid());
            if (result == CaptureHealth.Access.UNKNOWN) return;
            lastProbe = result;
            lastProbeAt = System.currentTimeMillis();
            for (Runner r : pending) r.access = result;
            android.util.Log.i("LogPortal", "Log access for " + pending.size()
                + " new runner(s): " + result);
        });
    }

    /** BLIND if any live runner is blind, else the last probe's answer. */
    public synchronized CaptureHealth.Access getAccess() {
        for (Runner r : runners.values()) {
            if (r.access == CaptureHealth.Access.BLIND && r.runFlag.get() && r.thread.isAlive()) {
                return CaptureHealth.Access.BLIND;
            }
        }
        return lastProbe == CaptureHealth.Access.BLIND ? CaptureHealth.Access.UNKNOWN : lastProbe;
    }

    public long getAccessCheckedAt() {
        return lastProbeAt;
    }

    /** One health input per config, enabled or not, for the screen, notification and /status. */
    public synchronized List<CaptureHealth.Input> snapshot() {
        Runner tagRunner = runners.get(TAG_RUNNER_KEY);
        List<CaptureHealth.Input> out = new ArrayList<>();
        for (ConfigStore.Config c : configStore.getAll()) {
            CaptureHealth.Input in = new CaptureHealth.Input(c.name, c.enabled);
            Runner r = c.isPackageMode() ? runners.get(c.name) : tagRunner;
            in.dormant = c.isPackageMode() && dormant.contains(c.name);
            in.hasRunner = r != null && (c.isPackageMode() || !c.tags.isEmpty());
            in.runnerAlive = r != null && r.runFlag.get() && r.thread.isAlive();
            in.access = r != null ? r.access : CaptureHealth.Access.UNKNOWN;
            in.linesSinceStart = counter(linesSinceStart, c.name).get();
            in.lastLineAt = counter(lastLineAt, c.name).get();
            out.add(in);
        }
        return out;
    }

    public CaptureHealth.Summary summary() {
        return CaptureHealth.summarize(snapshot());
    }

    @Override
    public void onConfigsChanged() {
        start(false);
    }

    /** True if at least one runner's logcat thread is still alive. */
    public synchronized boolean isRunning() {
        for (Runner r : runners.values()) {
            if (r.runFlag.get() && r.thread.isAlive()) return true;
        }
        return false;
    }

    public synchronized long getStartedAt() {
        return startedAt;
    }

    /** Combined human-readable filter description across all active runners. */
    public synchronized String getFilter() {
        if (runners.isEmpty()) return "";
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Runner> e : runners.entrySet()) {
            parts.add(e.getValue().description);
        }
        return String.join(" | ", parts);
    }

    // ===== runner lifecycle =====

    /**
     * @param sinceMs if > 0, only lines newer than this (logcat -T) so a restart does not
     *        re-store the whole ring buffer. 0 reads the buffer from the start, which is
     *        what recovers the lines logged while capture was blind.
     */
    private void startTagRunner(long sinceMs) {
        List<String> tags = configStore.getUnionTags();
        if (tags.isEmpty()) return;

        List<String> cmd = new ArrayList<>();
        cmd.add("logcat");
        cmd.add("-v");
        cmd.add("threadtime");
        addSince(cmd, sinceMs);
        for (String tag : tags) cmd.add(tag + ":V");
        cmd.add("*:S");

        for (ConfigStore.Config c : configStore.getEnabled()) {
            if (!c.isPackageMode()) counter(linesSinceStart, c.name).set(0);
        }
        Runner r = launchRunner(TAG_RUNNER_KEY, cmd, "tags=" + String.join(",", tags), null);
        if (r != null) runners.put(TAG_RUNNER_KEY, r);
    }

    private void startPackageRunner(ConfigStore.Config c, long sinceMs) {
        int uid = resolveUid(c.packageName);
        if (uid < 0) {
            if (dormant.add(c.name)) {
                android.util.Log.w("LogPortal", "Cannot resolve UID for package "
                    + c.packageName + " — config '" + c.name + "' is dormant");
            }
            return;
        }
        if (dormant.remove(c.name)) {
            android.util.Log.i("LogPortal", "Package " + c.packageName + " is installed now, "
                + "starting config '" + c.name + "'");
        }
        List<String> cmd = new ArrayList<>();
        cmd.add("logcat");
        cmd.add("-v");
        cmd.add("threadtime");
        addSince(cmd, sinceMs);
        cmd.add("--uid=" + uid);

        counter(linesSinceStart, c.name).set(0);
        Runner r = launchRunner(c.name, cmd,
            "package=" + c.packageName + " uid=" + uid, c.name);
        if (r != null) runners.put(c.name, r);
    }

    private static void addSince(List<String> cmd, long sinceMs) {
        if (sinceMs <= 0) return;
        cmd.add("-T");
        cmd.add(String.format(java.util.Locale.US, "%d.%03d", sinceMs / 1000, sinceMs % 1000));
    }

    private void countStored(List<LogDatabase.ParsedLog> batch) {
        long now = System.currentTimeMillis();
        Map<String, Integer> perConfig = new HashMap<>();
        for (LogDatabase.ParsedLog p : batch) {
            for (String name : p.matchedConfigs) {
                Integer n = perConfig.get(name);
                perConfig.put(name, n == null ? 1 : n + 1);
            }
        }
        for (Map.Entry<String, Integer> e : perConfig.entrySet()) {
            counter(linesSinceStart, e.getKey()).addAndGet(e.getValue());
            counter(lastLineAt, e.getKey()).set(now);
        }
    }

    /**
     * @param singleConfigOwner if non-null, every line from this runner is
     *        attributed to that one config name. If null, lines are matched by
     *        tag against the ConfigStore (tag-runner mode).
     */
    private Runner launchRunner(String key, List<String> cmd, String description,
                                final String singleConfigOwner) {
        try {
            final Process process = Runtime.getRuntime().exec(cmd.toArray(new String[0]));
            final AtomicBoolean runFlag = new AtomicBoolean(true);
            final AtomicLong endedAt = new AtomicLong(0);

            Thread thread = new Thread(() -> {
                List<LogDatabase.ParsedLog> batch = new ArrayList<>();
                long lastFlush = System.currentTimeMillis();
                final List<String> ownerSingleton = singleConfigOwner != null
                    ? Collections.singletonList(singleConfigOwner)
                    : null;
                try {
                    BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream())
                    );
                    String line;
                    while (runFlag.get() && (line = reader.readLine()) != null) {
                        if (line.length() > MAX_LINE_LENGTH) {
                            line = line.substring(0, MAX_LINE_LENGTH) + "...";
                        }
                        long now = System.currentTimeMillis();
                        LogDatabase.ParsedLog parsed = LogDatabase.parseLine(line, now);

                        if (ownerSingleton != null) {
                            // Package-mode: attribute every line to this config.
                            // Even un-parseable lines (no tag) get stored — they're
                            // legit output from the app's UID.
                            parsed.matchedConfigs = ownerSingleton;
                        } else {
                            // Tag-mode: skip un-parseable / un-matched lines
                            if (parsed.tag == null) continue;
                            parsed.matchedConfigs = configStore.getConfigsForTag(parsed.tag);
                            if (parsed.matchedConfigs == null || parsed.matchedConfigs.isEmpty()) continue;
                        }
                        batch.add(parsed);

                        boolean sizeFlush = batch.size() >= BATCH_SIZE;
                        boolean timeFlush = (now - lastFlush) >= FLUSH_INTERVAL_MS && !batch.isEmpty();
                        if (sizeFlush || timeFlush) {
                            try { db.insertAttributedBatch(batch); countStored(batch); }
                            catch (Exception e) { android.util.Log.e("LogPortal", "DB insert failed", e); }
                            batch.clear();
                            lastFlush = now;
                        }
                    }
                    if (!batch.isEmpty()) {
                        try { db.insertAttributedBatch(batch); countStored(batch); } catch (Exception ignored) {}
                    }
                } catch (Exception e) {
                    android.util.Log.e("LogPortal", "Runner '" + key + "' thread died", e);
                } finally {
                    endedAt.set(System.currentTimeMillis());
                    runFlag.set(false);
                    try { process.destroy(); } catch (Exception ignored) {}
                }
            }, "LogPortal-" + key);
            thread.setDaemon(true);
            thread.start();

            Runner r = new Runner();
            r.process = process;
            r.thread = thread;
            r.runFlag = runFlag;
            r.launchedAt = System.currentTimeMillis();
            r.endedAt = endedAt;
            r.description = description;
            r.configOwner = singleConfigOwner;
            return r;
        } catch (Exception e) {
            android.util.Log.e("LogPortal", "Failed to launch runner '" + key + "'", e);
            return null;
        }
    }

    private void stopRunner(String key) {
        Runner r = runners.remove(key);
        if (r == null) return;
        r.runFlag.set(false);
        try { if (r.process != null) r.process.destroy(); } catch (Exception ignored) {}
        try { if (r.thread != null) r.thread.interrupt(); } catch (Exception ignored) {}
    }

    private boolean sameConfig(Runner r, ConfigStore.Config c) {
        if (r == null || c == null) return false;
        // For package runners: same config means same packageName. UID changes
        // would also matter, but if package is same we trust resolveUid stays
        // stable until reinstall (which is rare and rebooting the service catches).
        if (r.configOwner == null) return false;
        return c.isPackageMode() && r.description.contains("package=" + c.packageName + " ");
    }

    private int resolveUid(String packageName) {
        if (packageName == null || packageName.isEmpty()) return -1;
        try {
            PackageManager pm = context.getPackageManager();
            return pm.getApplicationInfo(packageName, 0).uid;
        } catch (PackageManager.NameNotFoundException e) {
            return -1;
        }
    }

    private static class Runner {
        Process process;
        Thread thread;
        AtomicBoolean runFlag;
        long launchedAt;
        AtomicLong endedAt; // 0 while the runner thread is alive
        /** Decided by logd when this runner's logcat connected; set by the probe. */
        volatile CaptureHealth.Access access = CaptureHealth.Access.UNKNOWN;
        String description;
        String configOwner; // null for tag-runner
    }
}
