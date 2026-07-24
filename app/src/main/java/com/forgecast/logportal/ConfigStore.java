package com.forgecast.logportal;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Per-app capture configs. Each config has a name, an enabled flag, a tag list,
 * and per-config retention (max_count rows, max_days time window).
 *
 * Capture is the union of tags across all enabled configs. Each captured log is
 * matched at insert time to whichever enabled configs own its tag.
 */
public class ConfigStore {
    public static final int DEFAULT_MAX_COUNT = 500_000;
    public static final int DEFAULT_MAX_DAYS = 3;

    private static final String MIGRATION_PREFS = "logportal_migration";
    private static final String MIGRATION_KEY_V2 = "v2_migrated";
    private static final String LEGACY_PREFS = "logportal_filters";
    private static final String LEGACY_KEY_TAGS = "tags";

    public interface OnConfigsChangedListener {
        /** Called whenever capture-relevant config state changes (tags or enabled). */
        void onConfigsChanged();
    }

    private final Context context;
    private final LogDatabase db;
    private final List<OnConfigsChangedListener> listeners = new CopyOnWriteArrayList<>();

    // In-memory caches for hot paths (recomputed on any mutation)
    private volatile List<String> cachedUnionTags = Collections.emptyList();
    private volatile Map<String, List<String>> cachedTagToConfigs = Collections.emptyMap();

    public ConfigStore(Context context, LogDatabase db) {
        this.context = context.getApplicationContext();
        this.db = db;
        migrateFromLegacyIfNeeded();
        rebuildCaches();
    }

    // ----- public API -----

    public synchronized List<Config> getAll() {
        List<Config> out = new ArrayList<>();
        Cursor c = db.getReadableDatabase().query("configs",
            null, null, null, null, null, "name ASC");
        while (c.moveToNext()) out.add(Config.fromCursor(c));
        c.close();
        return out;
    }

    public synchronized Config get(String name) {
        Cursor c = db.getReadableDatabase().query("configs",
            null, "name = ?", new String[]{name}, null, null, null);
        Config out = c.moveToFirst() ? Config.fromCursor(c) : null;
        c.close();
        return out;
    }

    public synchronized List<Config> getEnabled() {
        List<Config> out = new ArrayList<>();
        Cursor c = db.getReadableDatabase().query("configs",
            null, "enabled = 1", null, null, null, "name ASC");
        while (c.moveToNext()) out.add(Config.fromCursor(c));
        c.close();
        return out;
    }

    /** Union of tags across all enabled configs. Cached. */
    public List<String> getUnionTags() {
        return cachedUnionTags;
    }

    /** For a given tag, returns names of enabled configs that own it. Cached. */
    public List<String> getConfigsForTag(String tag) {
        if (tag == null) return Collections.emptyList();
        List<String> hit = cachedTagToConfigs.get(tag);
        return hit != null ? hit : Collections.emptyList();
    }

    /**
     * Create a new config. Returns false if name already exists.
     * Either `tags` (non-empty) or `packageName` should be set to actually
     * capture anything; configs with neither are valid but dormant.
     * Setting both is allowed but `packageName` takes precedence at capture
     * time (the dedicated --uid process owns the config; tags are ignored).
     */
    public synchronized boolean create(String name, List<String> tags, String packageName,
                                       int maxCount, int maxDays, boolean enabled) {
        if (name == null || name.trim().isEmpty()) return false;
        if (get(name) != null) return false;

        ContentValues cv = new ContentValues();
        cv.put("name", name);
        cv.put("enabled", enabled ? 1 : 0);
        cv.put("tags", tagsToJson(tags));
        if (packageName != null && !packageName.trim().isEmpty()) {
            cv.put("package_name", packageName.trim());
        }
        cv.put("max_count", maxCount > 0 ? maxCount : DEFAULT_MAX_COUNT);
        cv.put("max_days", maxDays > 0 ? maxDays : DEFAULT_MAX_DAYS);
        cv.put("created_at", System.currentTimeMillis());

        long id = db.getWritableDatabase().insert("configs", null, cv);
        if (id < 0) return false;

        rebuildCaches();
        notifyChanged();
        return true;
    }

    /** Delete a config and all its log_configs join entries (CASCADE). */
    public synchronized boolean delete(String name) {
        int rows = db.getWritableDatabase()
            .delete("configs", "name = ?", new String[]{name});
        if (rows == 0) return false;
        rebuildCaches();
        notifyChanged();
        return true;
    }

    public synchronized boolean setEnabled(String name, boolean enabled) {
        ContentValues cv = new ContentValues();
        cv.put("enabled", enabled ? 1 : 0);
        int rows = db.getWritableDatabase()
            .update("configs", cv, "name = ?", new String[]{name});
        if (rows == 0) return false;
        rebuildCaches();
        notifyChanged();
        return true;
    }

    public synchronized boolean setTags(String name, List<String> tags) {
        ContentValues cv = new ContentValues();
        cv.put("tags", tagsToJson(tags));
        // Switching to tag mode clears package — semantics stay simple
        // (a config is in exactly one mode at a time from the user's view).
        cv.putNull("package_name");
        int rows = db.getWritableDatabase()
            .update("configs", cv, "name = ?", new String[]{name});
        if (rows == 0) return false;
        rebuildCaches();
        notifyChanged();
        return true;
    }

    /** Switch a config into package mode. Pass null to clear package mode. */
    public synchronized boolean setPackage(String name, String packageName) {
        ContentValues cv = new ContentValues();
        if (packageName == null || packageName.trim().isEmpty()) {
            cv.putNull("package_name");
        } else {
            cv.put("package_name", packageName.trim());
            // Switching to package mode wipes tags so the modes don't blend.
            cv.put("tags", "[]");
        }
        int rows = db.getWritableDatabase()
            .update("configs", cv, "name = ?", new String[]{name});
        if (rows == 0) return false;
        rebuildCaches();
        notifyChanged();
        return true;
    }

    public synchronized boolean setRetention(String name, int maxCount, int maxDays) {
        ContentValues cv = new ContentValues();
        if (maxCount > 0) cv.put("max_count", maxCount);
        if (maxDays > 0) cv.put("max_days", maxDays);
        if (cv.size() == 0) return false;
        int rows = db.getWritableDatabase()
            .update("configs", cv, "name = ?", new String[]{name});
        // Retention change does NOT require capture restart, so don't notify.
        return rows > 0;
    }

    public void addListener(OnConfigsChangedListener l) {
        if (l != null) listeners.add(l);
    }

    public void removeListener(OnConfigsChangedListener l) {
        listeners.remove(l);
    }

    // ----- internals -----

    private synchronized void rebuildCaches() {
        List<Config> enabled = getEnabled();
        Set<String> unionSet = new HashSet<>();
        Map<String, List<String>> tagMap = new HashMap<>();
        for (Config c : enabled) {
            for (String tag : c.tags) {
                unionSet.add(tag);
                List<String> owners = tagMap.get(tag);
                if (owners == null) {
                    owners = new ArrayList<>();
                    tagMap.put(tag, owners);
                }
                owners.add(c.name);
            }
        }
        cachedUnionTags = Collections.unmodifiableList(new ArrayList<>(unionSet));
        // Wrap each owners list as unmodifiable so callers can't mutate cache state
        Map<String, List<String>> frozen = new HashMap<>();
        for (Map.Entry<String, List<String>> e : tagMap.entrySet()) {
            frozen.put(e.getKey(), Collections.unmodifiableList(e.getValue()));
        }
        cachedTagToConfigs = Collections.unmodifiableMap(frozen);
    }

    private void notifyChanged() {
        for (OnConfigsChangedListener l : listeners) {
            try { l.onConfigsChanged(); }
            catch (Exception e) { android.util.Log.e("LogPortal", "listener threw", e); }
        }
    }

    private void migrateFromLegacyIfNeeded() {
        SharedPreferences mig = context.getSharedPreferences(MIGRATION_PREFS, Context.MODE_PRIVATE);
        if (mig.getBoolean(MIGRATION_KEY_V2, false)) return;

        SharedPreferences legacy = context.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE);
        String json = legacy.getString(LEGACY_KEY_TAGS, null);
        List<String> tags = parseTagsJson(json);

        if (!tags.isEmpty()) {
            create("default", tags, null, DEFAULT_MAX_COUNT, DEFAULT_MAX_DAYS, true);
        }

        mig.edit().putBoolean(MIGRATION_KEY_V2, true).apply();
        legacy.edit().clear().apply();
    }

    private static String tagsToJson(List<String> tags) {
        JSONArray arr = new JSONArray();
        if (tags != null) for (String t : tags) arr.put(t);
        return arr.toString();
    }

    private static List<String> parseTagsJson(String json) {
        List<String> out = new ArrayList<>();
        if (json == null) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) out.add(arr.getString(i));
        } catch (JSONException e) {
            // corrupted — treat as empty
        }
        return out;
    }

    // ----- value type -----

    public static class Config {
        public final String name;
        public final boolean enabled;
        public final List<String> tags;
        public final String packageName; // nullable — null means tag mode
        public final int maxCount;
        public final int maxDays;
        public final long createdAt;

        Config(String name, boolean enabled, List<String> tags, String packageName,
               int maxCount, int maxDays, long createdAt) {
            this.name = name;
            this.enabled = enabled;
            this.tags = Collections.unmodifiableList(new ArrayList<>(tags));
            this.packageName = packageName;
            this.maxCount = maxCount;
            this.maxDays = maxDays;
            this.createdAt = createdAt;
        }

        public boolean isPackageMode() {
            return packageName != null && !packageName.isEmpty();
        }

        static Config fromCursor(Cursor c) {
            int pkgIdx = c.getColumnIndex("package_name");
            String pkg = (pkgIdx >= 0 && !c.isNull(pkgIdx)) ? c.getString(pkgIdx) : null;
            return new Config(
                c.getString(c.getColumnIndexOrThrow("name")),
                c.getInt(c.getColumnIndexOrThrow("enabled")) == 1,
                parseTagsJson(c.getString(c.getColumnIndexOrThrow("tags"))),
                pkg,
                c.getInt(c.getColumnIndexOrThrow("max_count")),
                c.getInt(c.getColumnIndexOrThrow("max_days")),
                c.getLong(c.getColumnIndexOrThrow("created_at"))
            );
        }
    }
}
