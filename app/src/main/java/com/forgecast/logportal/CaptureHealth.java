package com.forgecast.logportal;

import java.util.List;

/**
 * Whether capture is really working, per config. Pure Java so it can be unit tested.
 *
 * "The service object exists" used to be reported as Running. That stayed green through a
 * dead logcat runner, a package that is not installed, and a runner that logd had silently
 * blinded (Android 13+ log access declined, e.g. after a reboot).
 */
public class CaptureHealth {
    public enum State {
        /** Runner alive with log access and has stored lines since it started. */
        CAPTURING,
        /** Runner alive with log access, nothing stored yet. Normal for a quiet app. */
        QUIET,
        /** Runner process ended, or never launched. */
        STOPPED,
        /** Package config whose package is not installed. */
        DORMANT,
        /** Runner alive but logd only hands it LogPortal's own lines. */
        BLIND,
        DISABLED;

        public String label() {
            switch (this) {
                case CAPTURING: return "Capturing";
                case QUIET: return "Quiet (no lines yet)";
                case STOPPED: return "Stopped";
                case DORMANT: return "Dormant (package not installed)";
                case BLIND: return "Blind (no log access)";
                default: return "Disabled";
            }
        }

        public boolean healthy() {
            return this == CAPTURING || this == QUIET;
        }
    }

    /**
     * Result of the log access probe, see {@link LogAccessProbe}. logd decides access once per
     * logcat reader, so it is a property of each runner, not of the app.
     */
    public enum Access { GRANTED, BLIND, UNKNOWN }

    public static class Input {
        public final String name;
        public final boolean enabled;
        public boolean dormant;
        public boolean hasRunner;
        public boolean runnerAlive;
        public long linesSinceStart;
        public long lastLineAt;
        /** Log access logd gave this config's runner when it was launched. */
        public Access access = Access.UNKNOWN;

        public Input(String name, boolean enabled) {
            this.name = name;
            this.enabled = enabled;
        }
    }

    public static class Summary {
        public int enabled;
        public int healthy;
        public boolean blind;
        public boolean allHealthy;
        public String headline;
    }

    public static State stateOf(Input in) {
        if (!in.enabled) return State.DISABLED;
        if (in.dormant) return State.DORMANT;
        if (!in.hasRunner || !in.runnerAlive) return State.STOPPED;
        if (in.access == Access.BLIND) return State.BLIND;
        return in.linesSinceStart > 0 ? State.CAPTURING : State.QUIET;
    }

    public static Summary summarize(List<Input> inputs) {
        Summary s = new Summary();
        for (Input in : inputs) {
            State st = stateOf(in);
            if (st == State.DISABLED) continue;
            s.enabled++;
            if (st.healthy()) s.healthy++;
            if (st == State.BLIND) s.blind = true;
        }
        s.allHealthy = s.healthy == s.enabled;
        if (s.enabled == 0) s.headline = "No configs enabled";
        else if (s.blind) s.headline = "Blind: log access not granted";
        else if (s.healthy == 0) s.headline = "Capture stopped";
        else s.headline = "Capturing " + s.healthy + " of " + s.enabled;
        return s;
    }
}
