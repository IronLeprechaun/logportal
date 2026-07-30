package com.forgecast.logportal;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class LogDatabase extends SQLiteOpenHelper {
    private static final String DB_NAME = "logportal.db";
    private static final int DB_VERSION = 3;
    private static final long THREE_DAYS_MS = 3L * 24 * 60 * 60 * 1000;
    private static final long ONE_DAY_MS = 24L * 60 * 60 * 1000;

    // Matches threadtime format: "03-26 12:34:56.789  1234  5678 I TagName : message"
    private static final Pattern THREADTIME_PATTERN = Pattern.compile(
        "^\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}\\.\\d+\\s+(\\d+)\\s+\\d+\\s+([VDIWEFA])\\s+(.+?)\\s*:\\s*(.*)"
    );

    public LogDatabase(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
        // WAL mode for better concurrent read/write performance
        getWritableDatabase().enableWriteAheadLogging();
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE logs (" +
            "  id INTEGER PRIMARY KEY AUTOINCREMENT," +
            "  timestamp INTEGER NOT NULL," +
            "  tag TEXT," +
            "  level TEXT," +
            "  pid INTEGER," +
            "  message TEXT," +
            "  raw TEXT NOT NULL" +
            ")"
        );
        db.execSQL("CREATE INDEX idx_logs_timestamp ON logs(timestamp)");
        db.execSQL("CREATE INDEX idx_logs_tag ON logs(tag)");

        createV2Tables(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            // v1 → v2: add configs/flags/log_configs tables. Preserve existing
            // logs table — pre-migration rows have no log_configs entries and
            // will only appear in unfiltered queries; they age out within 3 days.
            createV2Tables(db);
        }
        if (oldVersion < 3) {
            // v2 → v3: configs can specify a package name and run logcat with
            // --uid=<uid> to capture everything that app's process emits
            // (native + WebView console + system).
            db.execSQL("ALTER TABLE configs ADD COLUMN package_name TEXT");
        }
    }

    private void createV2Tables(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS configs (" +
            "  name TEXT PRIMARY KEY," +
            "  enabled INTEGER NOT NULL DEFAULT 1," +
            "  tags TEXT NOT NULL DEFAULT '[]'," +
            "  package_name TEXT," +
            "  max_count INTEGER NOT NULL DEFAULT 500000," +
            "  max_days INTEGER NOT NULL DEFAULT 3," +
            "  created_at INTEGER NOT NULL" +
            ")"
        );

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS flags (" +
            "  id INTEGER PRIMARY KEY AUTOINCREMENT," +
            "  timestamp INTEGER NOT NULL," +
            "  config_name TEXT NOT NULL," +
            "  description TEXT NOT NULL," +
            "  FOREIGN KEY (config_name) REFERENCES configs(name) ON DELETE CASCADE" +
            ")"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_flags_config_ts ON flags(config_name, timestamp)");

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS log_configs (" +
            "  log_id INTEGER NOT NULL," +
            "  config_name TEXT NOT NULL," +
            "  PRIMARY KEY (log_id, config_name)," +
            "  FOREIGN KEY (log_id) REFERENCES logs(id) ON DELETE CASCADE," +
            "  FOREIGN KEY (config_name) REFERENCES configs(name) ON DELETE CASCADE" +
            ")"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_log_configs_config ON log_configs(config_name)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_log_configs_log ON log_configs(log_id)");
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.setForeignKeyConstraintsEnabled(true);
    }

    // ===== legacy single-row insert (kept for back-compat) =====

    /** Insert a raw logcat line, parsing tag/level/pid from threadtime format. */
    public void insert(String rawLine, long timestamp) {
        ContentValues cv = new ContentValues();
        cv.put("timestamp", timestamp);
        cv.put("raw", rawLine);

        Matcher m = THREADTIME_PATTERN.matcher(rawLine);
        if (m.matches()) {
            cv.put("pid", Integer.parseInt(m.group(1)));
            cv.put("level", m.group(2));
            cv.put("tag", m.group(3).trim());
            cv.put("message", m.group(4));
        }

        getWritableDatabase().insert("logs", null, cv);
    }

    /** Batch insert without config attribution (legacy path used by current LogcatReader). */
    public void insertBatch(List<String> lines) {
        long now = System.currentTimeMillis();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (String line : lines) {
                ContentValues cv = new ContentValues();
                cv.put("timestamp", now);
                cv.put("raw", line);

                Matcher m = THREADTIME_PATTERN.matcher(line);
                if (m.matches()) {
                    cv.put("pid", Integer.parseInt(m.group(1)));
                    cv.put("level", m.group(2));
                    cv.put("tag", m.group(3).trim());
                    cv.put("message", m.group(4));
                }

                db.insert("logs", null, cv);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    // ===== v2: parse + insert with config attribution =====

    /** Parse a raw threadtime line into a structured entry (no DB I/O). */
    public static ParsedLog parseLine(String rawLine, long timestamp) {
        Matcher m = THREADTIME_PATTERN.matcher(rawLine);
        if (m.matches()) {
            return new ParsedLog(
                rawLine,
                timestamp,
                m.group(3).trim(),
                m.group(2),
                Integer.parseInt(m.group(1)),
                m.group(4)
            );
        }
        return new ParsedLog(rawLine, timestamp, null, null, 0, null);
    }

    /**
     * Insert a batch of parsed logs with config attribution. Each ParsedLog carries
     * the list of enabled config names whose tag list owns its tag.
     * Logs with no matched configs are skipped — capture only runs when at least
     * one config is enabled, and the union filter ensures every captured line
     * matches at least one config.
     */
    public void insertAttributedBatch(List<ParsedLog> entries) {
        if (entries == null || entries.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (ParsedLog e : entries) {
                if (e.matchedConfigs == null || e.matchedConfigs.isEmpty()) continue;

                ContentValues cv = new ContentValues();
                cv.put("timestamp", e.timestamp);
                cv.put("raw", e.raw);
                if (e.tag != null) cv.put("tag", e.tag);
                if (e.level != null) cv.put("level", e.level);
                if (e.pid > 0) cv.put("pid", e.pid);
                if (e.message != null) cv.put("message", e.message);

                long logId = db.insert("logs", null, cv);
                if (logId < 0) continue;

                for (String configName : e.matchedConfigs) {
                    ContentValues link = new ContentValues();
                    link.put("log_id", logId);
                    link.put("config_name", configName);
                    db.insertWithOnConflict("log_configs", null, link,
                        SQLiteDatabase.CONFLICT_IGNORE);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    // ===== queries =====

    /** Legacy query (no config scope). */
    public List<LogEntry> query(List<String> tags, long since, long until, String search, int limit) {
        SQLiteDatabase db = getReadableDatabase();

        StringBuilder where = new StringBuilder("1=1");
        List<String> args = new ArrayList<>();

        if (since > 0) {
            where.append(" AND timestamp > ?");
            args.add(String.valueOf(since));
        }
        if (until > 0) {
            where.append(" AND timestamp < ?");
            args.add(String.valueOf(until));
        }
        if (tags != null && !tags.isEmpty()) {
            StringBuilder placeholders = new StringBuilder();
            for (int i = 0; i < tags.size(); i++) {
                if (i > 0) placeholders.append(",");
                placeholders.append("?");
                args.add(tags.get(i));
            }
            where.append(" AND tag IN (").append(placeholders).append(")");
        }
        if (search != null && !search.isEmpty()) {
            where.append(" AND raw LIKE ?");
            args.add("%" + search + "%");
        }

        Cursor c = db.query("logs", null, where.toString(),
            args.toArray(new String[0]), null, null,
            "timestamp DESC", String.valueOf(limit > 0 ? limit : 500));

        List<LogEntry> results = new ArrayList<>();
        while (c.moveToNext()) {
            results.add(LogEntry.fromCursor(c));
        }
        c.close();

        Collections.reverse(results);
        return results;
    }

    /** Query logs scoped to a specific config via the log_configs join. */
    public List<LogEntry> queryForConfig(String configName, long since, long until,
                                         String search, int limit) {
        if (configName == null || configName.isEmpty()) {
            return query(null, since, until, search, limit);
        }

        StringBuilder sql = new StringBuilder(
            "SELECT l.* FROM logs l " +
            "JOIN log_configs lc ON lc.log_id = l.id " +
            "WHERE lc.config_name = ?"
        );
        List<String> args = new ArrayList<>();
        args.add(configName);

        if (since > 0) { sql.append(" AND l.timestamp > ?"); args.add(String.valueOf(since)); }
        if (until > 0) { sql.append(" AND l.timestamp < ?"); args.add(String.valueOf(until)); }
        if (search != null && !search.isEmpty()) {
            sql.append(" AND l.raw LIKE ?");
            args.add("%" + search + "%");
        }
        sql.append(" ORDER BY l.timestamp DESC LIMIT ?");
        args.add(String.valueOf(limit > 0 ? limit : 500));

        Cursor c = getReadableDatabase().rawQuery(sql.toString(), args.toArray(new String[0]));
        List<LogEntry> out = new ArrayList<>();
        while (c.moveToNext()) out.add(LogEntry.fromCursor(c));
        c.close();
        Collections.reverse(out);
        return out;
    }

    // ===== flags =====

    public long insertFlag(String configName, String description) {
        ContentValues cv = new ContentValues();
        cv.put("timestamp", System.currentTimeMillis());
        cv.put("config_name", configName);
        cv.put("description", description != null ? description : "");
        return getWritableDatabase().insert("flags", null, cv);
    }

    public List<Flag> queryFlags(String configName, long since, long until, int limit) {
        StringBuilder where = new StringBuilder("1=1");
        List<String> args = new ArrayList<>();
        if (configName != null && !configName.isEmpty()) {
            where.append(" AND config_name = ?");
            args.add(configName);
        }
        if (since > 0) { where.append(" AND timestamp > ?"); args.add(String.valueOf(since)); }
        if (until > 0) { where.append(" AND timestamp < ?"); args.add(String.valueOf(until)); }

        Cursor c = getReadableDatabase().query("flags", null, where.toString(),
            args.toArray(new String[0]), null, null,
            "timestamp DESC", String.valueOf(limit > 0 ? limit : 200));
        List<Flag> out = new ArrayList<>();
        while (c.moveToNext()) out.add(Flag.fromCursor(c));
        c.close();
        Collections.reverse(out);
        return out;
    }

    // ===== retention =====

    /** Legacy global purge — anything older than 3 days. Kept for unattributed (pre-v2) rows. */
    public int purgeOld() {
        long cutoff = System.currentTimeMillis() - THREE_DAYS_MS;
        return getWritableDatabase().delete("logs", "timestamp < ?",
            new String[]{String.valueOf(cutoff)});
    }

    /**
     * Per-config retention: drop join entries older than max_days OR beyond max_count newest,
     * then garbage-collect any logs that no longer have any config attribution.
     * Returns total log_configs rows removed.
     */
    public int purgeForConfig(String configName, int maxCount, int maxDays) {
        if (configName == null || configName.isEmpty()) return 0;
        SQLiteDatabase db = getWritableDatabase();
        int removed = 0;
        db.beginTransaction();
        try {
            if (maxDays > 0) {
                long cutoff = System.currentTimeMillis() - (long) maxDays * ONE_DAY_MS;
                removed += db.delete(
                    "log_configs",
                    "config_name = ? AND log_id IN (" +
                        "SELECT id FROM logs WHERE timestamp < ?" +
                    ")",
                    new String[]{configName, String.valueOf(cutoff)}
                );
            }

            if (maxCount > 0) {
                // Find the cutoff timestamp = the timestamp of the (maxCount+1)th newest log
                // for this config. Anything older than that gets unattributed.
                Cursor c = db.rawQuery(
                    "SELECT l.timestamp FROM logs l " +
                    "JOIN log_configs lc ON lc.log_id = l.id " +
                    "WHERE lc.config_name = ? " +
                    "ORDER BY l.timestamp DESC LIMIT 1 OFFSET ?",
                    new String[]{configName, String.valueOf(maxCount)}
                );
                Long cutoff = null;
                if (c.moveToFirst()) cutoff = c.getLong(0);
                c.close();

                if (cutoff != null) {
                    removed += db.delete(
                        "log_configs",
                        "config_name = ? AND log_id IN (" +
                            "SELECT id FROM logs WHERE timestamp <= ?" +
                        ")",
                        new String[]{configName, String.valueOf(cutoff)}
                    );
                }
            }

            // Orphan cleanup: logs with no remaining join entries.
            // Note: this does NOT touch pre-v2 unattributed legacy rows because
            // the subquery only finds logs that *previously* had join entries
            // (it's a generic NOT EXISTS, but legacy rows never had any —
            // they'd all be deleted here too). To protect them: only orphan-
            // clean rows whose id appears in the affected set we just touched.
            // Simpler: piggyback purgeOld() to age out the legacy ones globally.
            db.execSQL(
                "DELETE FROM logs WHERE id IN (" +
                "  SELECT l.id FROM logs l " +
                "  WHERE NOT EXISTS (SELECT 1 FROM log_configs lc WHERE lc.log_id = l.id) " +
                "  AND l.timestamp < ?" +
                ")",
                new Object[]{System.currentTimeMillis() - THREE_DAYS_MS}
            );

            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return removed;
    }

    // ===== stats =====

    public long getCount() {
        Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM logs", null);
        c.moveToFirst();
        long count = c.getLong(0);
        c.close();
        return count;
    }

    public long getOldestTimestamp() {
        Cursor c = getReadableDatabase().rawQuery("SELECT MIN(timestamp) FROM logs", null);
        c.moveToFirst();
        long ts = c.isNull(0) ? 0 : c.getLong(0);
        c.close();
        return ts;
    }

    /**
     * Newest captured log time, or 0 when the store is empty.
     *
     * This is the only honest liveness signal the store can give: a reader THREAD being alive
     * says nothing about whether anything is actually landing. /stats reported active=true with
     * totalLogs=0 for an unknown stretch, which read as "healthy" and sent a debugging session
     * chasing the wrong layer.
     */
    public long getNewestTimestamp() {
        Cursor c = getReadableDatabase().rawQuery("SELECT MAX(timestamp) FROM logs", null);
        c.moveToFirst();
        long ts = c.isNull(0) ? 0 : c.getLong(0);
        c.close();
        return ts;
    }

    public long getDatabaseSize(Context context) {
        return context.getDatabasePath(DB_NAME).length();
    }

    public void clearAll() {
        SQLiteDatabase db = getWritableDatabase();
        db.delete("log_configs", null, null);
        db.delete("flags", null, null);
        db.delete("logs", null, null);
    }

    /** Per-config row count + oldest timestamp + flag count. */
    public Map<String, ConfigStats> getStatsPerConfig() {
        Map<String, ConfigStats> out = new HashMap<>();

        Cursor c = getReadableDatabase().rawQuery(
            "SELECT lc.config_name, COUNT(*) AS cnt, MIN(l.timestamp) AS oldest " +
            "FROM log_configs lc JOIN logs l ON l.id = lc.log_id " +
            "GROUP BY lc.config_name", null
        );
        while (c.moveToNext()) {
            String name = c.getString(0);
            out.put(name, new ConfigStats(name, c.getLong(1), c.getLong(2), 0));
        }
        c.close();

        Cursor f = getReadableDatabase().rawQuery(
            "SELECT config_name, COUNT(*) FROM flags GROUP BY config_name", null
        );
        while (f.moveToNext()) {
            String name = f.getString(0);
            long flagCount = f.getLong(1);
            ConfigStats existing = out.get(name);
            if (existing != null) {
                out.put(name, new ConfigStats(name, existing.logCount, existing.oldestTimestamp, flagCount));
            } else {
                out.put(name, new ConfigStats(name, 0, 0, flagCount));
            }
        }
        f.close();

        return out;
    }

    // ===== value types =====

    public static class ParsedLog {
        public final String raw;
        public final long timestamp;
        public final String tag;
        public final String level;
        public final int pid;
        public final String message;
        public List<String> matchedConfigs;

        public ParsedLog(String raw, long timestamp, String tag, String level, int pid, String message) {
            this.raw = raw;
            this.timestamp = timestamp;
            this.tag = tag;
            this.level = level;
            this.pid = pid;
            this.message = message;
        }
    }

    public static class LogEntry {
        public final long id;
        public final long timestamp;
        public final String tag;
        public final String level;
        public final int pid;
        public final String message;
        public final String raw;

        LogEntry(long id, long timestamp, String tag, String level, int pid, String message, String raw) {
            this.id = id;
            this.timestamp = timestamp;
            this.tag = tag;
            this.level = level;
            this.pid = pid;
            this.message = message;
            this.raw = raw;
        }

        static LogEntry fromCursor(Cursor c) {
            return new LogEntry(
                c.getLong(c.getColumnIndexOrThrow("id")),
                c.getLong(c.getColumnIndexOrThrow("timestamp")),
                c.isNull(c.getColumnIndexOrThrow("tag")) ? "" : c.getString(c.getColumnIndexOrThrow("tag")),
                c.isNull(c.getColumnIndexOrThrow("level")) ? "" : c.getString(c.getColumnIndexOrThrow("level")),
                c.isNull(c.getColumnIndexOrThrow("pid")) ? 0 : c.getInt(c.getColumnIndexOrThrow("pid")),
                c.isNull(c.getColumnIndexOrThrow("message")) ? "" : c.getString(c.getColumnIndexOrThrow("message")),
                c.getString(c.getColumnIndexOrThrow("raw"))
            );
        }
    }

    public static class Flag {
        public final long id;
        public final long timestamp;
        public final String configName;
        public final String description;

        Flag(long id, long timestamp, String configName, String description) {
            this.id = id;
            this.timestamp = timestamp;
            this.configName = configName;
            this.description = description;
        }

        static Flag fromCursor(Cursor c) {
            return new Flag(
                c.getLong(c.getColumnIndexOrThrow("id")),
                c.getLong(c.getColumnIndexOrThrow("timestamp")),
                c.getString(c.getColumnIndexOrThrow("config_name")),
                c.getString(c.getColumnIndexOrThrow("description"))
            );
        }
    }

    public static class ConfigStats {
        public final String configName;
        public final long logCount;
        public final long oldestTimestamp;
        public final long flagCount;

        public ConfigStats(String configName, long logCount, long oldestTimestamp, long flagCount) {
            this.configName = configName;
            this.logCount = logCount;
            this.oldestTimestamp = oldestTimestamp;
            this.flagCount = flagCount;
        }
    }
}
