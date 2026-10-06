package com.forgecast.logportal;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fi.iki.elonen.NanoHTTPD;

public class LogServer extends NanoHTTPD {
    private static final String DEFAULT_CONFIG = "default";

    private final LogDatabase db;
    private final LogcatReader reader;
    private final ConfigStore configStore;

    // /configs/:name and /configs/:name/(toggle|tags|package|retention)
    private static final Pattern CONFIG_NAME_PATH =
        Pattern.compile("^/configs/([^/]+)(?:/(toggle|tags|package|retention))?$");

    public LogServer(int port, LogDatabase db, LogcatReader reader, ConfigStore configStore) {
        super(port);
        this.db = db;
        this.reader = reader;
        this.configStore = configStore;
    }

    @Override
    public Response serve(IHTTPSession session) {
        Response response;
        String uri = session.getUri();
        Method method = session.getMethod();

        if (method == Method.OPTIONS) {
            response = newFixedLengthResponse(Response.Status.OK, "text/plain", "");
            addCorsHeaders(response);
            return response;
        }

        try {
            // ----- new v2 endpoints -----
            if ("/configs".equals(uri) && method == Method.GET) {
                response = handleListConfigs();
            } else if ("/configs".equals(uri) && method == Method.POST) {
                response = handleCreateConfig(session);
            } else if (uri.startsWith("/configs/")) {
                Matcher m = CONFIG_NAME_PATH.matcher(uri);
                if (m.matches()) {
                    String name = m.group(1);
                    String action = m.group(2);
                    if (action == null && method == Method.DELETE) {
                        response = handleDeleteConfig(name);
                    } else if ("toggle".equals(action) && method == Method.POST) {
                        response = handleToggleConfig(name, session);
                    } else if ("tags".equals(action) && method == Method.POST) {
                        response = handleSetTags(name, session);
                    } else if ("package".equals(action) && method == Method.POST) {
                        response = handleSetPackage(name, session);
                    } else if ("retention".equals(action) && method == Method.POST) {
                        response = handleSetRetention(name, session);
                    } else {
                        response = notFound();
                    }
                } else {
                    response = notFound();
                }
            } else if ("/timeline".equals(uri) && method == Method.GET) {
                response = handleGetTimeline(session);
            } else if ("/stats".equals(uri) && method == Method.GET) {
                response = handleGetStats();
            } else if ("/status".equals(uri) && method == Method.GET) {
                response = handleGetStatus();
            } else if ("/clear".equals(uri) && method == Method.POST) {
                response = handleClear();

            // ----- back-compat endpoints (deprecated, removed in step 6) -----
            } else if ("/start".equals(uri) && method == Method.POST) {
                response = handleLegacyStart(session);
            } else if ("/stop".equals(uri) && method == Method.POST) {
                response = handleLegacyStop();
            } else if ("/filters".equals(uri) && method == Method.GET) {
                response = handleLegacyGetFilters();
            } else if ("/filters".equals(uri) && method == Method.POST) {
                response = handleLegacySetFilters(session);
            } else {
                response = notFound();
            }
        } catch (Exception e) {
            response = newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                "{\"error\":\"" + jsonEscape(e.getMessage()) + "\"}");
        }

        addCorsHeaders(response);
        return response;
    }

    // ===== new endpoints =====

    private Response handleListConfigs() throws Exception {
        JSONArray arr = new JSONArray();
        for (ConfigStore.Config c : configStore.getAll()) arr.put(configToJson(c));
        JSONObject json = new JSONObject();
        json.put("configs", arr);
        return ok(json);
    }

    private Response handleCreateConfig(IHTTPSession session) throws Exception {
        JSONObject body = readBody(session);
        if (body == null) return badRequest("Missing body");

        String name = body.optString("name", "").trim();
        if (name.isEmpty()) return badRequest("name is required");

        List<String> tags = parseTagArray(body.optJSONArray("tags"));
        String pkg = body.optString("package", "").trim();
        int maxCount = body.optInt("max_count", ConfigStore.DEFAULT_MAX_COUNT);
        int maxDays = body.optInt("max_days", ConfigStore.DEFAULT_MAX_DAYS);
        boolean enabled = body.optBoolean("enabled", true);

        if (!configStore.create(name, tags, pkg.isEmpty() ? null : pkg, maxCount, maxDays, enabled)) {
            return conflict("Config already exists: " + name);
        }
        return ok(configToJson(configStore.get(name)));
    }

    private Response handleDeleteConfig(String name) throws Exception {
        if (!configStore.delete(name)) return notFound();
        JSONObject json = new JSONObject();
        json.put("success", true);
        json.put("name", name);
        return ok(json);
    }

    private Response handleToggleConfig(String name, IHTTPSession session) throws Exception {
        JSONObject body = readBody(session);
        if (body == null) return badRequest("Missing body");
        boolean enabled = body.getBoolean("enabled");
        if (!configStore.setEnabled(name, enabled)) return notFound();
        return ok(configToJson(configStore.get(name)));
    }

    private Response handleSetTags(String name, IHTTPSession session) throws Exception {
        JSONObject body = readBody(session);
        if (body == null) return badRequest("Missing body");
        List<String> tags = parseTagArray(body.getJSONArray("tags"));
        if (!configStore.setTags(name, tags)) return notFound();
        return ok(configToJson(configStore.get(name)));
    }

    private Response handleSetPackage(String name, IHTTPSession session) throws Exception {
        JSONObject body = readBody(session);
        if (body == null) return badRequest("Missing body");
        String pkg = body.optString("package", "").trim();
        if (!configStore.setPackage(name, pkg.isEmpty() ? null : pkg)) return notFound();
        return ok(configToJson(configStore.get(name)));
    }

    private Response handleSetRetention(String name, IHTTPSession session) throws Exception {
        JSONObject body = readBody(session);
        if (body == null) return badRequest("Missing body");
        int maxCount = body.optInt("max_count", -1);
        int maxDays = body.optInt("max_days", -1);
        if (!configStore.setRetention(name, maxCount, maxDays)) return notFound();
        return ok(configToJson(configStore.get(name)));
    }

    /**
     * Unified agent-friendly endpoint: logs + flags merged by timestamp, with a
     * standalone flag summary.
     *
     * Params:
     *   config     — required, the config name to scope to
     *   since      — epoch ms lower bound (exclusive)
     *   until      — epoch ms upper bound (exclusive)
     *   limit      — max logs to return (default 5000, hard cap 20000)
     *   include    — "both" (default), "logs", or "flags"
     *   search     — substring match on raw log content (logs only)
     *   all_flags  — "true" to ignore since/until for the flags array (timeline still scoped)
     *   format     — "json" (default) or "text"
     *
     * Response (JSON):
     *   { config, flags: [...], timeline: [...], nextCursor, hitLimit, totalLogs }
     *
     * Response (text): merged stream with === FLAG === markers.
     */
    private Response handleGetTimeline(IHTTPSession session) throws Exception {
        Map<String, String> p = session.getParms();
        String configName = p.get("config");
        if (configName == null || configName.isEmpty()) {
            return badRequest("config is required");
        }
        long since = parseLong(p.get("since"), 0);
        long until = parseLong(p.get("until"), 0);
        int limit = (int) parseLong(p.get("limit"), 5000);
        if (limit > 20000) limit = 20000;
        if (limit <= 0) limit = 5000;
        String include = p.containsKey("include") ? p.get("include") : "both";
        String search = p.containsKey("search") ? p.get("search") : "";
        boolean allFlags = "true".equalsIgnoreCase(p.get("all_flags"));
        String format = p.containsKey("format") ? p.get("format") : "json";

        boolean wantLogs = !"flags".equalsIgnoreCase(include);
        boolean wantFlags = !"logs".equalsIgnoreCase(include);

        List<LogDatabase.LogEntry> logs = wantLogs
            ? db.queryForConfig(configName, since, until, search, limit)
            : new ArrayList<>();

        List<LogDatabase.Flag> flags;
        if (wantFlags) {
            flags = allFlags
                ? db.queryFlags(configName, 0, 0, 1000)
                : db.queryFlags(configName, since, until, 1000);
        } else {
            flags = new ArrayList<>();
        }

        if ("text".equalsIgnoreCase(format)) {
            return renderTimelineText(configName, logs, flags);
        }

        // JSON: timeline is logs + flags merged by timestamp ascending
        JSONArray timeline = new JSONArray();
        int li = 0, fi = 0;
        // Use only the in-window flags for the merged timeline even if all_flags
        // returned a broader set above.
        List<LogDatabase.Flag> timelineFlags = allFlags && wantFlags
            ? db.queryFlags(configName, since, until, 1000)
            : flags;
        while (li < logs.size() || fi < timelineFlags.size()) {
            boolean takeLog = fi >= timelineFlags.size()
                || (li < logs.size() && logs.get(li).timestamp <= timelineFlags.get(fi).timestamp);
            if (takeLog) {
                LogDatabase.LogEntry e = logs.get(li++);
                JSONObject o = new JSONObject();
                o.put("type", "log");
                o.put("timestamp", e.timestamp);
                o.put("tag", e.tag);
                o.put("level", e.level);
                o.put("pid", e.pid);
                o.put("raw", e.raw);
                timeline.put(o);
            } else {
                LogDatabase.Flag f = timelineFlags.get(fi++);
                JSONObject o = new JSONObject();
                o.put("type", "flag");
                o.put("timestamp", f.timestamp);
                o.put("id", f.id);
                o.put("description", f.description);
                timeline.put(o);
            }
        }

        JSONArray flagsArr = new JSONArray();
        for (LogDatabase.Flag f : flags) flagsArr.put(flagToJson(f));

        JSONObject out = new JSONObject();
        out.put("config", configName);
        out.put("flags", flagsArr);
        out.put("timeline", timeline);
        out.put("hitLimit", logs.size() >= limit);
        // Cursor for paging further back: pass as ?until=<cursor> on next call
        out.put("nextCursor", logs.isEmpty() ? null : logs.get(0).timestamp);
        out.put("totalLogs", logs.size());
        out.put("totalFlags", flags.size());
        return ok(out);
    }

    private Response renderTimelineText(String configName,
                                        List<LogDatabase.LogEntry> logs,
                                        List<LogDatabase.Flag> flags) {
        StringBuilder sb = new StringBuilder();
        sb.append("# config: ").append(configName).append("\n");
        sb.append("# logs: ").append(logs.size())
            .append("  flags: ").append(flags.size()).append("\n\n");

        int li = 0, fi = 0;
        while (li < logs.size() || fi < flags.size()) {
            boolean takeLog = fi >= flags.size()
                || (li < logs.size() && logs.get(li).timestamp <= flags.get(fi).timestamp);
            if (takeLog) {
                sb.append(logs.get(li++).raw).append('\n');
            } else {
                LogDatabase.Flag f = flags.get(fi++);
                sb.append("=== FLAG #").append(f.id)
                    .append(" @ ").append(f.timestamp)
                    .append(" — \"").append(f.description.replace("\"", "\\\"")).append("\" ===\n");
            }
        }
        Response r = newFixedLengthResponse(Response.Status.OK, "text/plain", sb.toString());
        return r;
    }

    /**
     * How long the store may go without a new line before capture is treated as stalled.
     * Generous on purpose: a quiet app legitimately logs nothing for minutes, and calling that
     * "down" would be its own kind of lie.
     */
    private static final long CAPTURE_STALE_MS = 15 * 60 * 1000L;

    private Response handleGetStats() throws Exception {
        JSONObject json = new JSONObject();
        json.put("totalLogs", db.getCount());
        json.put("oldestTimestamp", db.getOldestTimestamp());

        // "active" now means CAPTURE IS WORKING, not "a thread object exists". The old meaning
        // reported healthy while nothing was being stored, which is the most expensive kind of
        // wrong: it looks like an answer. readerRunning keeps the raw thread state for anyone
        // who genuinely wants it, and lastInsertAt/staleSeconds let a caller judge for itself.
        long newest = db.getNewestTimestamp();
        long staleMs = newest > 0 ? Math.max(0, System.currentTimeMillis() - newest) : -1;
        boolean running = reader.isRunning();
        json.put("readerRunning", running);
        json.put("lastInsertAt", newest);
        json.put("staleSeconds", staleMs < 0 ? -1 : staleMs / 1000);
        json.put("active", running && newest > 0 && staleMs <= CAPTURE_STALE_MS
            && reader.getAccess() != CaptureHealth.Access.BLIND);
        json.put("filter", reader.getFilter());

        JSONArray configs = new JSONArray();
        Map<String, LogDatabase.ConfigStats> perConfig = db.getStatsPerConfig();
        for (ConfigStore.Config c : configStore.getAll()) {
            LogDatabase.ConfigStats s = perConfig.get(c.name);
            JSONObject co = new JSONObject();
            co.put("name", c.name);
            co.put("enabled", c.enabled);
            co.put("logCount", s != null ? s.logCount : 0);
            co.put("oldestTimestamp", s != null ? s.oldestTimestamp : 0);
            co.put("flagCount", s != null ? s.flagCount : 0);
            co.put("max_count", c.maxCount);
            co.put("max_days", c.maxDays);
            configs.put(co);
        }
        json.put("configs", configs);
        return ok(json);
    }

    private Response handleGetStatus() throws Exception {
        JSONObject json = new JSONObject();
        // Same redefinition as /stats — the two must not disagree about what "active" means.
        long newest = db.getNewestTimestamp();
        long staleMs = newest > 0 ? Math.max(0, System.currentTimeMillis() - newest) : -1;
        boolean running = reader.isRunning();
        json.put("readerRunning", running);
        json.put("lastInsertAt", newest);
        json.put("staleSeconds", staleMs < 0 ? -1 : staleMs / 1000);
        json.put("active", running && newest > 0 && staleMs <= CAPTURE_STALE_MS);
        json.put("filter", reader.getFilter());
        json.put("buffered", db.getCount());
        json.put("startedAt", reader.getStartedAt());
        long startedAt = reader.getStartedAt();
        json.put("uptime", startedAt > 0 ? (System.currentTimeMillis() - startedAt) / 1000 : 0);

        // Per-config truth, the same state the app screen and the notification show.
        CaptureHealth.Access access = reader.getAccess();
        List<CaptureHealth.Input> health = reader.snapshot();
        CaptureHealth.Summary summary = CaptureHealth.summarize(health);
        if (access == CaptureHealth.Access.BLIND) json.put("active", false);
        JSONObject capture = new JSONObject();
        capture.put("headline", summary.headline);
        capture.put("enabled", summary.enabled);
        capture.put("healthy", summary.healthy);
        capture.put("allHealthy", summary.allHealthy);
        capture.put("logAccess", access.name().toLowerCase());
        capture.put("logAccessCheckedAt", reader.getAccessCheckedAt());
        json.put("capture", capture);

        Map<String, CaptureHealth.Input> byName = new HashMap<>();
        for (CaptureHealth.Input in : health) byName.put(in.name, in);
        JSONArray configs = new JSONArray();
        for (ConfigStore.Config c : configStore.getAll()) {
            JSONObject co = configToJson(c);
            CaptureHealth.Input in = byName.get(c.name);
            if (in != null) {
                co.put("state", CaptureHealth.stateOf(in).name().toLowerCase());
                co.put("runnerAlive", in.runnerAlive);
                co.put("dormant", in.dormant);
                co.put("linesSinceStart", in.linesSinceStart);
                co.put("lastLineAt", in.lastLineAt);
            }
            configs.put(co);
        }
        json.put("configs", configs);
        return ok(json);
    }

    private Response handleClear() throws Exception {
        db.clearAll();
        JSONObject json = new JSONObject();
        json.put("success", true);
        return ok(json);
    }

    // ===== back-compat (legacy single-config flat tag list) =====

    private Response handleLegacyStart(IHTTPSession session) throws Exception {
        // Capture is now config-driven. Map legacy /start to: ensure `default`
        // config exists and is enabled; if a filter string was provided, parse
        // its tags and write them onto `default`.
        JSONObject body = readBody(session);
        String filter = body != null ? body.optString("filter", "") : "";
        ensureDefaultConfig();
        if (!filter.isEmpty()) {
            List<String> tags = parseLogcatFilterTags(filter);
            if (!tags.isEmpty()) configStore.setTags(DEFAULT_CONFIG, tags);
        }
        configStore.setEnabled(DEFAULT_CONFIG, true);

        JSONObject json = new JSONObject();
        json.put("success", true);
        json.put("filter", reader.getFilter());
        return ok(json);
    }

    private Response handleLegacyStop() throws Exception {
        // Disable `default` config. Other configs (if any) keep capturing.
        configStore.setEnabled(DEFAULT_CONFIG, false);
        JSONObject json = new JSONObject();
        json.put("success", true);
        return ok(json);
    }

    private Response handleLegacyGetFilters() throws Exception {
        ConfigStore.Config c = configStore.get(DEFAULT_CONFIG);
        List<String> tags = (c != null) ? c.tags : new ArrayList<>();
        JSONObject json = new JSONObject();
        JSONArray arr = new JSONArray();
        for (String t : tags) arr.put(t);
        json.put("tags", arr);
        json.put("logcatFilter", buildLogcatFilter(tags));
        return ok(json);
    }

    private Response handleLegacySetFilters(IHTTPSession session) throws Exception {
        JSONObject body = readBody(session);
        if (body == null) return badRequest("Missing body");
        List<String> tags = parseTagArray(body.getJSONArray("tags"));
        ensureDefaultConfig();
        configStore.setTags(DEFAULT_CONFIG, tags);

        JSONObject json = new JSONObject();
        JSONArray arr = new JSONArray();
        for (String t : tags) arr.put(t);
        json.put("success", true);
        json.put("tags", arr);
        json.put("logcatFilter", buildLogcatFilter(tags));
        return ok(json);
    }

    private void ensureDefaultConfig() {
        if (configStore.get(DEFAULT_CONFIG) == null) {
            configStore.create(DEFAULT_CONFIG, new ArrayList<>(), null,
                ConfigStore.DEFAULT_MAX_COUNT, ConfigStore.DEFAULT_MAX_DAYS, true);
        }
    }

    // ===== helpers =====

    private static JSONObject configToJson(ConfigStore.Config c) throws Exception {
        JSONObject json = new JSONObject();
        json.put("name", c.name);
        json.put("enabled", c.enabled);
        JSONArray tags = new JSONArray();
        for (String t : c.tags) tags.put(t);
        json.put("tags", tags);
        json.put("package", c.packageName != null ? c.packageName : JSONObject.NULL);
        json.put("mode", c.isPackageMode() ? "package" : "tags");
        json.put("max_count", c.maxCount);
        json.put("max_days", c.maxDays);
        json.put("created_at", c.createdAt);
        return json;
    }

    private static JSONObject flagToJson(LogDatabase.Flag f) throws Exception {
        JSONObject json = new JSONObject();
        json.put("id", f.id);
        json.put("timestamp", f.timestamp);
        json.put("config", f.configName);
        json.put("description", f.description);
        return json;
    }

    private static List<String> parseTagArray(JSONArray arr) throws Exception {
        List<String> tags = new ArrayList<>();
        if (arr == null) return tags;
        for (int i = 0; i < arr.length(); i++) {
            String t = arr.getString(i).trim();
            if (!t.isEmpty()) tags.add(t);
        }
        return tags;
    }

    /** Parse a logcat filter string ("Foo:V Bar:V *:S") back to tag names. */
    private static List<String> parseLogcatFilterTags(String filter) {
        List<String> out = new ArrayList<>();
        if (filter == null) return out;
        for (String part : filter.split("\\s+")) {
            if (part.isEmpty() || part.startsWith("*")) continue;
            int colon = part.indexOf(':');
            String tag = colon >= 0 ? part.substring(0, colon) : part;
            if (!tag.isEmpty()) out.add(tag);
        }
        return out;
    }

    private static String buildLogcatFilter(List<String> tags) {
        if (tags.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String tag : tags) {
            if (sb.length() > 0) sb.append(" ");
            sb.append(tag).append(":V");
        }
        sb.append(" *:S");
        return sb.toString();
    }

    private static JSONObject readBody(IHTTPSession session) throws Exception {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        if (postData == null || postData.isEmpty()) return null;
        return new JSONObject(postData);
    }

    private static long parseLong(String s, long fallback) {
        if (s == null) return fallback;
        try { return Long.parseLong(s); } catch (Exception e) { return fallback; }
    }

    private static String jsonEscape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private Response ok(JSONObject json) {
        return newFixedLengthResponse(Response.Status.OK, "application/json", json.toString());
    }

    private Response badRequest(String msg) {
        return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
            "{\"error\":\"" + jsonEscape(msg) + "\"}");
    }

    private Response notFound() {
        return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json",
            "{\"error\":\"Not found\"}");
    }

    private Response conflict(String msg) {
        return newFixedLengthResponse(Response.Status.CONFLICT, "application/json",
            "{\"error\":\"" + jsonEscape(msg) + "\"}");
    }

    private void addCorsHeaders(Response response) {
        response.addHeader("Access-Control-Allow-Origin", "*");
        response.addHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        response.addHeader("Access-Control-Allow-Headers", "Content-Type");
    }
}
