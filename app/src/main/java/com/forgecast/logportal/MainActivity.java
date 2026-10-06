package com.forgecast.logportal;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.content.Intent;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends AppCompatActivity {
    private TextView statusText;
    private TextView lineCountText;
    private TextView serverInfoText;
    private TextView permissionText;
    private TextView storageStats;
    private Button toggleButton;
    private Button addConfigButton;
    private Button flagNowButton;
    private Button viewFlagsButton;
    private LinearLayout configList;
    private Handler handler;
    private LogDatabase localDb;
    private ConfigStore localConfigStore;
    private static final long ACCESS_PROMPT_COOLDOWN_MS = 60 * 1000;
    private static long lastAccessPromptAt = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // Use service's instances when available, otherwise create local ones for UI.
        // Either way, both point at the same SQLite DB so writes are coherent.
        localDb = (LogcatService.db != null) ? LogcatService.db : new LogDatabase(this);
        localConfigStore = (LogcatService.configStore != null)
            ? LogcatService.configStore
            : new ConfigStore(this, localDb);

        statusText = findViewById(R.id.statusText);
        lineCountText = findViewById(R.id.lineCount);
        serverInfoText = findViewById(R.id.serverInfo);
        permissionText = findViewById(R.id.permissionText);
        storageStats = findViewById(R.id.storageStats);
        toggleButton = findViewById(R.id.toggleButton);
        addConfigButton = findViewById(R.id.addConfigButton);
        flagNowButton = findViewById(R.id.flagNowButton);
        viewFlagsButton = findViewById(R.id.viewFlagsButton);
        configList = findViewById(R.id.configList);

        toggleButton.setOnClickListener(v -> {
            if (LogcatService.running) {
                stopService(new Intent(this, LogcatService.class));
                handler.postDelayed(this::updateUI, 500);
            } else {
                requestNotificationPermissionAndStart();
            }
        });

        addConfigButton.setOnClickListener(v -> showAddConfigDialog());
        flagNowButton.setOnClickListener(v -> showFlagDialog());
        viewFlagsButton.setOnClickListener(v -> showViewFlagsDialog());

        checkReadLogsPermission();
        handler = new Handler(Looper.getMainLooper());

        // Auto-start service if not already running
        if (!LogcatService.running) {
            requestNotificationPermissionAndStart();
        }

        // Ask once to whitelist from battery optimization — required for true 24/7
        // capture on phones with aggressive Doze (Xiaomi/Samsung especially).
        maybeRequestBatteryOptimizationWhitelist();
    }

    private void maybeRequestBatteryOptimizationWhitelist() {
        SharedPreferences prefs = getSharedPreferences("logportal_runtime", Context.MODE_PRIVATE);
        if (prefs.getBoolean("battery_opt_asked", false)) return;

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
            prefs.edit().putBoolean("battery_opt_asked", true).apply();
            return;
        }

        new AlertDialog.Builder(this)
            .setTitle("Keep LogPortal running 24/7?")
            .setMessage("Android may kill the capture service to save battery. Whitelisting LogPortal lets it survive Doze and aggressive killers — recommended.")
            .setPositiveButton("Whitelist", (d, w) -> {
                try {
                    Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                } catch (Exception e) {
                    android.util.Log.e("LogPortal", "Battery whitelist intent failed", e);
                }
                prefs.edit().putBoolean("battery_opt_asked", true).apply();
            })
            .setNegativeButton("Skip", (d, w) ->
                prefs.edit().putBoolean("battery_opt_asked", true).apply())
            .show();
    }

    // ===== config list rendering =====

    private void refreshConfigList() {
        configList.removeAllViews();
        List<ConfigStore.Config> configs = localConfigStore.getAll();
        Map<String, LogDatabase.ConfigStats> statsByName = localDb.getStatsPerConfig();
        Map<String, CaptureHealth.State> states = captureStates();

        if (configs.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No configs yet. Tap + Add to capture logs from an app.");
            empty.setTextColor(0xFF888888);
            empty.setTextSize(14);
            empty.setPadding(0, 16, 0, 16);
            configList.addView(empty);
            return;
        }

        for (ConfigStore.Config c : configs) {
            configList.addView(buildConfigCard(c, statsByName.get(c.name), states.get(c.name)));
        }
    }

    /** Per-config capture state, empty when the service is not running. */
    private Map<String, CaptureHealth.State> captureStates() {
        Map<String, CaptureHealth.State> out = new HashMap<>();
        LogcatReader r = LogcatService.reader;
        if (!LogcatService.running || r == null) return out;
        for (CaptureHealth.Input in : r.snapshot()) out.put(in.name, CaptureHealth.stateOf(in));
        return out;
    }

    private static int colorFor(CaptureHealth.State s) {
        switch (s) {
            case CAPTURING: return 0xFF4CAF50;
            case QUIET: return 0xFF8BC34A;
            case DORMANT: return 0xFFFFC107;
            case DISABLED: return 0xFF888888;
            default: return 0xFFFF5722;
        }
    }

    private View buildConfigCard(ConfigStore.Config c, LogDatabase.ConfigStats stats,
                                 CaptureHealth.State state) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(20, 16, 20, 16);
        card.setBackgroundColor(0xFF2a2a4a);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(0, 0, 0, 12);
        card.setLayoutParams(cardLp);

        // Row 1: switch + name + edit + delete
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL);

        Switch toggle = new Switch(this);
        toggle.setChecked(c.enabled);
        toggle.setOnCheckedChangeListener((v, checked) -> {
            localConfigStore.setEnabled(c.name, checked);
            refreshConfigList();
        });
        row1.addView(toggle);

        TextView name = new TextView(this);
        name.setText("  " + c.name);
        name.setTextColor(0xFFffffff);
        name.setTextSize(18);
        name.setLayoutParams(new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row1.addView(name);

        Button editBtn = new Button(this);
        editBtn.setText("Edit");
        editBtn.setTextSize(12);
        editBtn.setOnClickListener(v -> showEditConfigDialog(c));
        row1.addView(editBtn);

        Button deleteBtn = new Button(this);
        deleteBtn.setText("Delete");
        deleteBtn.setTextSize(12);
        deleteBtn.setOnClickListener(v -> confirmDeleteConfig(c.name));
        row1.addView(deleteBtn);

        card.addView(row1);

        // Row 2: what capture is really doing for this config
        TextView stateLine = new TextView(this);
        stateLine.setTextSize(14);
        stateLine.setPadding(0, 8, 0, 0);
        if (state != null) {
            stateLine.setText(state.label());
            stateLine.setTextColor(colorFor(state));
        } else {
            stateLine.setText(c.enabled ? "Not capturing (service stopped)" : "Disabled");
            stateLine.setTextColor(c.enabled ? 0xFFFF5722 : 0xFF888888);
        }
        card.addView(stateLine);

        // Row 3: filter mode (package or tags)
        TextView filterLine = new TextView(this);
        filterLine.setTextColor(0xFFBBBBBB);
        filterLine.setTextSize(13);
        filterLine.setPadding(0, 4, 0, 4);
        if (c.isPackageMode()) {
            filterLine.setText("Package: " + c.packageName);
        } else if (!c.tags.isEmpty()) {
            filterLine.setText("Tags: " + String.join(", ", c.tags));
        } else {
            filterLine.setText("(no filter — config will not capture anything)");
        }
        card.addView(filterLine);

        // Row 4: retention + stats
        TextView retentionLine = new TextView(this);
        retentionLine.setTextColor(0xFF888888);
        retentionLine.setTextSize(12);
        long count = stats != null ? stats.logCount : 0;
        long flagCount = stats != null ? stats.flagCount : 0;
        retentionLine.setText("Keeps " + c.maxDays + " days / " + formatCount(c.maxCount)
            + " max  |  " + formatCount(count) + " logs, " + flagCount + " flags stored");
        card.addView(retentionLine);

        return card;
    }

    private static String formatCount(long n) {
        if (n >= 1_000_000) return String.format("%.1fM", n / 1_000_000.0);
        if (n >= 1_000) return String.format("%.1fK", n / 1_000.0);
        return String.valueOf(n);
    }

    private void confirmDeleteConfig(String name) {
        new AlertDialog.Builder(this)
            .setTitle("Delete config '" + name + "'?")
            .setMessage("Removes the config and all its captured logs and flags.")
            .setPositiveButton("Delete", (d, w) -> {
                localConfigStore.delete(name);
                refreshConfigList();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    // ===== add / edit config dialogs =====

    private void showAddConfigDialog() {
        showConfigDialog(null);
    }

    private void showEditConfigDialog(ConfigStore.Config existing) {
        showConfigDialog(existing);
    }

    private void showConfigDialog(ConfigStore.Config existing) {
        boolean isNew = (existing == null);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(48, 32, 48, 16);

        EditText nameInput = new EditText(this);
        nameInput.setHint("Config name (e.g. kit, lantern)");
        nameInput.setSingleLine(true);
        if (!isNew) {
            nameInput.setText(existing.name);
            nameInput.setEnabled(false);
        }
        layout.addView(nameInput);

        // Mode toggle. Package mode is default for new configs — captures
        // EVERYTHING the app's process emits (native + WebView console + system).
        // Tags mode is the fallback for cross-app capture by tag name.
        final android.widget.RadioGroup modeGroup = new android.widget.RadioGroup(this);
        modeGroup.setOrientation(android.widget.RadioGroup.HORIZONTAL);
        modeGroup.setPadding(0, 16, 0, 8);
        final android.widget.RadioButton modePackage = new android.widget.RadioButton(this);
        modePackage.setText("Package (recommended)");
        modePackage.setId(View.generateViewId());
        modePackage.setTextColor(0xFFffffff);
        final android.widget.RadioButton modeTags = new android.widget.RadioButton(this);
        modeTags.setText("Tags");
        modeTags.setId(View.generateViewId());
        modeTags.setTextColor(0xFFffffff);
        modeGroup.addView(modePackage);
        modeGroup.addView(modeTags);
        layout.addView(modeGroup);

        final EditText packageInput = new EditText(this);
        packageInput.setHint("App package name (e.g. com.reagent.aicharactercall)");
        packageInput.setSingleLine(true);
        layout.addView(packageInput);

        final EditText tagsInput = new EditText(this);
        tagsInput.setHint("Tags, comma-separated (e.g. AlarmPlugin, KitOverlayService)");
        tagsInput.setSingleLine(false);
        layout.addView(tagsInput);

        // Initial state — package mode for new, match existing config otherwise
        boolean startInPackageMode = isNew || (existing != null && existing.isPackageMode());
        if (startInPackageMode) {
            modePackage.setChecked(true);
            tagsInput.setVisibility(View.GONE);
            if (!isNew && existing.packageName != null) packageInput.setText(existing.packageName);
        } else {
            modeTags.setChecked(true);
            packageInput.setVisibility(View.GONE);
            if (existing != null) tagsInput.setText(String.join(", ", existing.tags));
        }
        modeGroup.setOnCheckedChangeListener((g, checkedId) -> {
            boolean pkg = checkedId == modePackage.getId();
            packageInput.setVisibility(pkg ? View.VISIBLE : View.GONE);
            tagsInput.setVisibility(pkg ? View.GONE : View.VISIBLE);
        });

        EditText daysInput = new EditText(this);
        daysInput.setHint("Max days (default 3)");
        daysInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        if (!isNew) daysInput.setText(String.valueOf(existing.maxDays));
        layout.addView(daysInput);

        EditText countInput = new EditText(this);
        countInput.setHint("Max log count (default 500000)");
        countInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        if (!isNew) countInput.setText(String.valueOf(existing.maxCount));
        layout.addView(countInput);

        new AlertDialog.Builder(this)
            .setTitle(isNew ? "Add config" : "Edit '" + existing.name + "'")
            .setView(layout)
            .setPositiveButton("Save", (d, w) -> {
                String name = nameInput.getText().toString().trim();
                if (name.isEmpty()) return;
                boolean pkgMode = modePackage.isChecked();
                String pkg = pkgMode ? packageInput.getText().toString().trim() : null;
                List<String> tags = pkgMode
                    ? new ArrayList<>()
                    : parseCommaTags(tagsInput.getText().toString());
                int days = parseIntOr(daysInput.getText().toString(), ConfigStore.DEFAULT_MAX_DAYS);
                int count = parseIntOr(countInput.getText().toString(), ConfigStore.DEFAULT_MAX_COUNT);

                if (isNew) {
                    localConfigStore.create(name, tags, pkg, count, days, true);
                } else {
                    if (pkgMode) {
                        localConfigStore.setPackage(name, pkg);
                    } else {
                        localConfigStore.setTags(name, tags);
                    }
                    localConfigStore.setRetention(name, count, days);
                }
                refreshConfigList();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private static List<String> parseCommaTags(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        for (String t : s.split(",")) {
            String trimmed = t.trim();
            if (!trimmed.isEmpty()) out.add(trimmed);
        }
        return out;
    }

    private static int parseIntOr(String s, int fallback) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return fallback; }
    }

    // ===== flag dialogs =====

    private void showFlagDialog() {
        List<ConfigStore.Config> configs = localConfigStore.getAll();
        if (configs.isEmpty()) {
            new AlertDialog.Builder(this)
                .setTitle("No configs yet")
                .setMessage("Add a config first — flags are scoped to a config.")
                .setPositiveButton("OK", null)
                .show();
            return;
        }

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(48, 32, 48, 16);

        Spinner configSpinner = new Spinner(this);
        List<String> configNames = new ArrayList<>();
        for (ConfigStore.Config c : configs) configNames.add(c.name);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
            android.R.layout.simple_spinner_dropdown_item, configNames);
        configSpinner.setAdapter(adapter);
        layout.addView(configSpinner);

        EditText descInput = new EditText(this);
        descInput.setHint("What's happening? (e.g. checkout flow started)");
        descInput.setMinLines(2);
        layout.addView(descInput);

        new AlertDialog.Builder(this)
            .setTitle("Flag this moment")
            .setView(layout)
            .setPositiveButton("Submit", (d, w) -> {
                String configName = (String) configSpinner.getSelectedItem();
                String desc = descInput.getText().toString().trim();
                localDb.insertFlag(configName, desc);
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void showViewFlagsDialog() {
        List<LogDatabase.Flag> flags = localDb.queryFlags(null, 0, 0, 100);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(32, 16, 32, 16);

        if (flags.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No flags yet.");
            empty.setTextColor(0xFF888888);
            layout.addView(empty);
        } else {
            for (LogDatabase.Flag f : flags) {
                TextView row = new TextView(this);
                String when = DateFormat.format("MMM d HH:mm:ss", new Date(f.timestamp)).toString();
                row.setText("[" + when + "] " + f.configName + " — " + f.description);
                row.setTextColor(0xFFffffff);
                row.setTextSize(13);
                row.setPadding(0, 8, 0, 8);
                layout.addView(row);
            }
        }

        new AlertDialog.Builder(this)
            .setTitle("Recent flags (" + flags.size() + ")")
            .setView(layout)
            .setPositiveButton("Close", null)
            .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        retryBlindCapture();
        refreshConfigList();
        updateUI();
        handler.post(uiUpdater);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(uiUpdater);
    }

    private final Runnable uiUpdater = new Runnable() {
        @Override
        public void run() {
            retryBlindCapture();
            updateUI();
            refreshConfigList();
            handler.postDelayed(this, 2000);
        }
    };

    /**
     * Android only shows its "allow access to all device logs" prompt for a logcat started
     * while LogPortal is on screen. If capture went blind (after a reboot the boot start runs
     * in the background), relaunch the blind runners while we are visible so the prompt can
     * appear. Android remembers a decline for about a minute, so this retries once a minute
     * while the screen stays open; the same cooldown keeps "Don't allow" from re-prompting
     * the instant the prompt closes and resumes us.
     */
    private void retryBlindCapture() {
        LogcatReader r = LogcatService.reader;
        if (!LogcatService.running || r == null) return;
        long now = System.currentTimeMillis();
        if (r.getAccess() != CaptureHealth.Access.BLIND) return;
        if (now - lastAccessPromptAt < ACCESS_PROMPT_COOLDOWN_MS) return;
        lastAccessPromptAt = now;
        r.restartBlind();
    }

    private void requestNotificationPermissionAndStart() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        } else {
            startLogcatService();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == 1) {
            startLogcatService();
        }
    }

    private void startLogcatService() {
        Intent intent = new Intent(this, LogcatService.class);
        startForegroundService(intent);
        handler.postDelayed(this::updateUI, 500);
    }

    private void checkReadLogsPermission() {
        int result = checkSelfPermission(Manifest.permission.READ_LOGS);
        boolean granted = result == PackageManager.PERMISSION_GRANTED;
        permissionText.setText(granted
            ? "READ_LOGS: granted"
            : "READ_LOGS: not granted\nadb shell pm grant com.forgecast.logportal android.permission.READ_LOGS");
        permissionText.setTextColor(granted ? 0xFF4CAF50 : 0xFFFF5722);
    }

    private void updateUI() {
        boolean isRunning = LogcatService.running;
        LogDatabase d = (LogcatService.db != null) ? LogcatService.db : localDb;
        long logCount = d != null ? d.getCount() : 0;

        LogcatReader r = LogcatService.reader;
        if (isRunning && r != null) {
            CaptureHealth.Summary s = r.summary();
            statusText.setText(s.headline);
            int color;
            if (s.enabled == 0) color = 0xFF888888;
            else if (s.allHealthy) color = 0xFF4CAF50;
            else if (s.healthy > 0) color = 0xFFFFC107;
            else color = 0xFFFF5722;
            statusText.setTextColor(color);
        } else {
            statusText.setText("Stopped");
            statusText.setTextColor(0xFFFF5722);
        }
        lineCountText.setText(logCount + " logs stored");
        serverInfoText.setText("http://localhost:" + LogcatService.PORT);
        toggleButton.setText(isRunning ? "Stop" : "Start");

        // Storage stats
        if (d != null) {
            long oldest = d.getOldestTimestamp();
            long dbSize = d.getDatabaseSize(this);
            String ageStr = "empty";
            if (oldest > 0) {
                long ageHours = (System.currentTimeMillis() - oldest) / (1000 * 60 * 60);
                if (ageHours < 1) ageStr = "< 1 hour";
                else if (ageHours < 24) ageStr = ageHours + " hours";
                else ageStr = (ageHours / 24) + " days, " + (ageHours % 24) + " hours";
            }
            String sizeStr;
            if (dbSize < 1024 * 1024) sizeStr = String.format("%.0f KB", dbSize / 1024.0);
            else sizeStr = String.format("%.1f MB", dbSize / (1024.0 * 1024.0));
            String hbStr = formatHeartbeat();
            storageStats.setText("Storage: " + sizeStr + " | Oldest: " + ageStr
                + " | per-config retention" + hbStr);
        } else {
            storageStats.setText("Storage: service not running");
        }
    }

    private String formatHeartbeat() {
        SharedPreferences prefs = getSharedPreferences(LogcatService.HEARTBEAT_PREFS, Context.MODE_PRIVATE);
        long last = prefs.getLong(LogcatService.HEARTBEAT_KEY, 0);
        if (last == 0) return "";
        long ageMin = (System.currentTimeMillis() - last) / 60_000;
        if (ageMin < 1) return " | heartbeat just now";
        return " | heartbeat " + ageMin + " min ago";
    }
}
