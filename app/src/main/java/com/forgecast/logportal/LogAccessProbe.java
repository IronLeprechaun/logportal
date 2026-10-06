package com.forgecast.logportal;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Asks logd whether LogPortal can read other apps' logs right now.
 *
 * Since Android 13 an app holding READ_LOGS still needs a one-time "access all device logs"
 * approval, which lasts only for the app process and can only be shown while the app is in
 * the foreground. Started from BootReceiver after a reboot, the request is declined without
 * any error: logcat runs and returns only LogPortal's own lines. Reproduced on an API 34
 * emulator (tests/evidence/reboot-before-fix-*.json).
 *
 * The probe dumps the newest lines with the uid column; any line from another uid proves
 * access. A real device always has system_server chatter in the last few hundred lines.
 */
public class LogAccessProbe {
    private static final int PROBE_LINES = 300;
    private static final long PROBE_TIMEOUT_MS = 5 * 60 * 1000;

    /** "MM-DD hh:mm:ss.mmm <uid> <pid> <tid> <level> ..." from `-v threadtime -v uid`. */
    private static final Pattern UID_LINE = Pattern.compile(
        "^\\d\\d-\\d\\d\\s+\\d\\d:\\d\\d:\\d\\d\\.\\d+\\s+(\\S+)\\s+\\d+\\s+\\d+\\s+[VDIWEFA]\\s.*");

    public static CaptureHealth.Access classify(List<String> lines, int myUid) {
        String mine = String.valueOf(myUid);
        boolean sawParsable = false;
        boolean sawHeader = false;
        for (String line : lines) {
            if (line.startsWith("--------- ")) { sawHeader = true; continue; }
            Matcher m = UID_LINE.matcher(line);
            if (!m.matches()) continue;
            sawParsable = true;
            if (!m.group(1).equals(mine)) return CaptureHealth.Access.GRANTED;
        }
        return (sawParsable || sawHeader) ? CaptureHealth.Access.BLIND : CaptureHealth.Access.UNKNOWN;
    }

    /**
     * Blocking: run off the main thread. While the app is in the foreground and access is not
     * yet decided, logd waits on the system prompt, so a timeout returns UNKNOWN.
     */
    public static CaptureHealth.Access run(int myUid) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{
                "logcat", "-d", "-t", String.valueOf(PROBE_LINES), "-v", "threadtime", "-v", "uid"});
            final Process proc = p;
            final List<String> lines = new ArrayList<>();
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        synchronized (lines) { lines.add(line); }
                    }
                } catch (Exception ignored) {}
            }, "LogPortal-probe");
            reader.setDaemon(true);
            reader.start();
            if (!p.waitFor(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return CaptureHealth.Access.UNKNOWN;
            reader.join(1000);
            synchronized (lines) { return classify(new ArrayList<>(lines), myUid); }
        } catch (Exception e) {
            android.util.Log.e("LogPortal", "Log access probe failed", e);
            return CaptureHealth.Access.UNKNOWN;
        } finally {
            if (p != null) p.destroy();
        }
    }
}
