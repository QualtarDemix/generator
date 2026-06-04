package com.generator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import java.awt.Desktop;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class DashboardMain {

    private static final int    PORT       = 9090;
    private static final String LOG_FILE   = "./media/upload_log.json";
    private static final String RUN_LOG    = "./media/smart_run.log";
    private static final String STATE_FILE = "./media/.run_state";

    // Must match OrchestratorMain.PLATFORM_LIMITS
    private static final Map<String, Integer> DAILY_LIMITS = Map.of(
        "youtube-short", 3, "youtube-video", 2,
        "instagram-reel", 3,
        "facebook-reel", 3, "facebook-video", 2,
        "dailymotion", 12, "bluesky", 8, "mastodon", 6
    );

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/",             ex -> { if (!ex.getRequestURI().getPath().equals("/")) { ex.sendResponseHeaders(404,-1); return; } serve(ex, "text/html; charset=utf-8", dashboardHtml().getBytes(StandardCharsets.UTF_8)); });
        server.createContext("/api/uploads",  ex -> serve(ex, "application/json", uploadsJson().getBytes(StandardCharsets.UTF_8)));
        server.createContext("/api/history",  ex -> serve(ex, "application/json", historyJson().getBytes(StandardCharsets.UTF_8)));
        server.createContext("/api/downloads",ex -> serve(ex, "application/json", downloadsJson().getBytes(StandardCharsets.UTF_8)));
        server.createContext("/api/activity", ex -> serve(ex, "application/json", activityJson().getBytes(StandardCharsets.UTF_8)));
        server.createContext("/api/failures", ex -> serve(ex, "application/json", failuresJson().getBytes(StandardCharsets.UTF_8)));
        server.createContext("/api/stats",    ex -> serve(ex, "application/json", statsJson().getBytes(StandardCharsets.UTF_8)));
        server.createContext("/api/log",        ex -> serve(ex, "application/json", logLines().getBytes(StandardCharsets.UTF_8)));
        server.createContext("/api/cron/status",ex -> serve(ex, "application/json", cronStatus().getBytes(StandardCharsets.UTF_8)));
        server.createContext("/api/cron/start", ex -> { cronStart();  serve(ex, "application/json", cronStatus().getBytes(StandardCharsets.UTF_8)); });
        server.createContext("/api/cron/stop",  ex -> { cronStop();   serve(ex, "application/json", cronStatus().getBytes(StandardCharsets.UTF_8)); });
        server.createContext("/api/run",        ex -> {
            String q = ex.getRequestURI().getQuery();
            String plats = ""; boolean forceBudget = false;
            if (q != null) for (String kv : q.split("&")) {
                if (kv.startsWith("platforms=")) plats = kv.substring("platforms=".length());
                if (kv.equals("force_budget=1")) forceBudget = true;
            }
            serve(ex, "application/json", runNow(plats, forceBudget).getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/api/run/stop", ex -> serve(ex, "application/json", stopRun().getBytes(StandardCharsets.UTF_8)));
        server.start();
        System.out.println("Dashboard → http://localhost:" + PORT);
        if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI.create("http://localhost:" + PORT));
    }

    private static void serve(com.sun.net.httpserver.HttpExchange ex, String ct, byte[] body) throws java.io.IOException {
        ex.getResponseHeaders().set("Content-Type", ct);
        ex.sendResponseHeaders(200, body.length);
        try (var out = ex.getResponseBody()) { out.write(body); }
    }

    // ── /api/stats ────────────────────────────────────────────────────────────
    private static String statsJson() {
        try {
            ObjectMapper m = new ObjectMapper();
            ObjectNode result = m.createObjectNode();
            String today = java.time.LocalDate.now().toString();

            // Daily limits
            ObjectNode limits = m.createObjectNode();
            DAILY_LIMITS.forEach(limits::put);
            result.set("limits", limits);

            // Today's upload counts from log
            ObjectNode todayCounts = m.createObjectNode();
            Path logPath = Path.of(LOG_FILE);
            int totalToday = 0, totalWeek = 0, totalAll = 0;
            String weekAgo = java.time.LocalDate.now().minusDays(7).toString();
            if (Files.exists(logPath)) {
                JsonNode log = m.readTree(logPath.toFile());
                // today counts per platform (daily tracker is authoritative)
                log.path("daily").path(today).fields().forEachRemaining(e -> todayCounts.put(e.getKey(), e.getValue().asInt(0)));
                // totalToday = sum of daily tracker (handles old/new platform name variants)
                for (JsonNode v : todayCounts) totalToday += v.asInt(0);
                // all-time and week totals from upload records
                for (JsonNode uploads : log.path("uploads")) {
                    for (JsonNode item : uploads) {
                        totalAll++;
                        String at = item.isObject() ? item.path("uploadedAt").asText("") : "";
                        if (!at.isEmpty() && at.substring(0,10).compareTo(weekAgo) >= 0) totalWeek++;
                    }
                }
            }
            result.set("todayCounts", todayCounts);
            result.put("totalToday", totalToday);
            result.put("totalWeek", totalWeek);
            result.put("totalAll", totalAll);

            // Failure counts — total and per-platform for today
            int failCount = 0;
            ObjectNode todayFailCounts = m.createObjectNode();
            if (Files.exists(logPath)) {
                JsonNode log = m.readTree(logPath.toFile());
                for (JsonNode fa : log.path("failures")) failCount += fa.size();
                log.path("failures").fields().forEachRemaining(e -> {
                    for (JsonNode item : e.getValue()) {
                        String at   = item.path("failedAt").asText("");
                        String plat = item.path("platform").asText("");
                        // failedAt is a UTC Instant — convert to local date before comparing
                        String failDate = "";
                        try { failDate = java.time.Instant.parse(at)
                                .atZone(java.time.ZoneId.systemDefault())
                                .toLocalDate().toString(); } catch (Exception ignored) {}
                        if (today.equals(failDate) && !plat.isEmpty())
                            todayFailCounts.put(plat, todayFailCounts.path(plat).asInt(0) + 1);
                    }
                });
            }
            result.put("failures", failCount);
            result.set("todayFailCounts", todayFailCounts);

            // Today's upload/failure sequence per platform (for per-slot bar coloring)
            // Each entry is "ok" or "fail", ordered by timestamp
            if (Files.exists(logPath)) {
                JsonNode log = m.readTree(logPath.toFile());
                java.util.Map<String, java.util.List<long[]>> events = new java.util.HashMap<>(); // platform -> [[ts, 0=ok/1=fail]]
                log.path("uploads").fields().forEachRemaining(fileEntry -> {
                    for (JsonNode item : fileEntry.getValue()) {
                        if (!item.isObject()) continue;
                        String plat = item.path("platform").asText("");
                        String at   = item.path("uploadedAt").asText("");
                        if (plat.isEmpty() || at.isEmpty()) continue;
                        try {
                            java.time.Instant inst = java.time.Instant.parse(at);
                            String d = inst.atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString();
                            if (today.equals(d)) events.computeIfAbsent(plat, k -> new java.util.ArrayList<>()).add(new long[]{inst.toEpochMilli(), 0});
                        } catch (Exception ignored) {}
                    }
                });
                log.path("failures").fields().forEachRemaining(fileEntry -> {
                    for (JsonNode item : fileEntry.getValue()) {
                        String plat = item.path("platform").asText("");
                        String at   = item.path("failedAt").asText("");
                        if (plat.isEmpty() || at.isEmpty()) continue;
                        try {
                            java.time.Instant inst = java.time.Instant.parse(at);
                            String d = inst.atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString();
                            if (today.equals(d)) events.computeIfAbsent(plat, k -> new java.util.ArrayList<>()).add(new long[]{inst.toEpochMilli(), 1});
                        } catch (Exception ignored) {}
                    }
                });
                ObjectNode todaySequence = m.createObjectNode();
                events.forEach((plat, list) -> {
                    list.sort(java.util.Comparator.comparingLong(a -> a[0]));
                    ArrayNode seq = m.createArrayNode();
                    list.forEach(e -> seq.add(e[1] == 0 ? "ok" : "fail"));
                    todaySequence.set(plat, seq);
                });
                result.set("todaySequence", todaySequence);
            }

            // Run state
            long lastRunTs = 0; int runsToday = 0; int nextGapMin = 0;
            Path stPath = Path.of(STATE_FILE);
            if (Files.exists(stPath)) {
                List<String> lines = Files.readAllLines(stPath);
                if (lines.size() >= 3 && today.equals(lines.get(0).trim())) {
                    runsToday = Integer.parseInt(lines.get(1).trim());
                    lastRunTs = Long.parseLong(lines.get(2).trim());
                    if (lines.size() >= 4) nextGapMin = Integer.parseInt(lines.get(3).trim());
                }
            }
            if (nextGapMin <= 0) nextGapMin = 150; // default display fallback
            // Detect active run from lock file
            String runState = "idle";
            Path lockPath = Path.of("./media/.run_lock");
            if (Files.exists(lockPath)) {
                try { runState = "running-" + Files.readString(lockPath).trim(); } catch (Exception ignored) { runState = "running"; }
            }

            // Count today's runs by type from run history
            int runsManual = 0, runsScheduled = 0, runsForce = 0;
            Path histPath = Path.of("./media/.run_history.json");
            if (Files.exists(histPath)) {
                JsonNode hist = m.readTree(histPath.toFile());
                for (JsonNode run : hist.path("runs")) {
                    if (today.equals(run.path("date").asText(""))) {
                        switch (run.path("runType").asText("")) {
                            case "manual":    runsManual++;    break;
                            case "scheduled":
                            case "catchup":   runsScheduled++; break;
                            case "force":     runsForce++;     break;
                        }
                    }
                }
            }

            result.put("lastRunTs",    lastRunTs);
            result.put("runsToday",    runsToday);
            result.put("runsManual",   runsManual);
            result.put("runsScheduled", runsScheduled);
            result.put("runsForce",    runsForce);
            result.put("nextGapMin",   nextGapMin);
            result.put("nextRunTs",    lastRunTs > 0 ? lastRunTs + (long) nextGapMin * 60 : 0);
            result.put("runState",     runState);

            return m.writeValueAsString(result);
        } catch (Exception e) { return "{}"; }
    }

    // ── /api/uploads ──────────────────────────────────────────────────────────
    private static String uploadsJson() {
        try {
            Path p = Path.of(LOG_FILE);
            if (!Files.exists(p)) return "[]";
            ObjectMapper m = new ObjectMapper();
            JsonNode log = m.readTree(p.toFile());
            Map<String, List<ObjectNode>> byDate = new TreeMap<>(Comparator.reverseOrder());
            log.path("uploads").fields().forEachRemaining(e -> {
                String file = e.getKey();
                for (JsonNode item : e.getValue()) {
                    ObjectNode u = m.createObjectNode();
                    u.put("videoFile", file);
                    if (item.isTextual()) {
                        u.put("platform",""); u.put("uploadedAt",""); u.put("url",""); u.put("title","(legacy)"); u.put("description",""); u.put("hashtags","");
                        byDate.computeIfAbsent("unknown", k -> new ArrayList<>()).add(u);
                    } else {
                        String at = item.path("uploadedAt").asText("");
                        u.put("platform",    item.path("platform").asText());
                        u.put("uploadedAt",  at);
                        u.put("url",         item.path("url").asText(""));
                        u.put("title",       item.path("title").asText(""));
                        u.put("description", item.path("description").asText(""));
                        u.put("hashtags",    item.path("hashtags").asText(""));
                        // Use local date (not UTC substring) so Today tab matches local clock
                        String localDate = "unknown";
                        try { localDate = java.time.Instant.parse(at)
                                .atZone(java.time.ZoneId.systemDefault())
                                .toLocalDate().toString(); } catch (Exception ignored) {}
                        byDate.computeIfAbsent(localDate, k->new ArrayList<>()).add(u);
                    }
                }
            });
            ArrayNode result = m.createArrayNode();
            byDate.forEach((date, list) -> {
                list.sort((a, b) -> b.path("uploadedAt").asText("").compareTo(a.path("uploadedAt").asText("")));
                ObjectNode g = m.createObjectNode(); g.put("date", date);
                ArrayNode arr = m.createArrayNode(); list.forEach(arr::add); g.set("uploads", arr);
                result.add(g);
            });
            return m.writeValueAsString(result);
        } catch (Exception e) { return "[]"; }
    }

    // ── /api/history ──────────────────────────────────────────────────────────
    private static String historyJson() {
        try {
            Path p = Path.of(LOG_FILE);
            if (!Files.exists(p)) return "[]";
            ObjectMapper m = new ObjectMapper();
            JsonNode log = m.readTree(p.toFile());
            // Build per-video rows
            Map<String, List<ObjectNode>> byFile = new LinkedHashMap<>();
            log.path("uploads").fields().forEachRemaining(e -> {
                List<ObjectNode> list = new ArrayList<>();
                for (JsonNode item : e.getValue()) {
                    if (!item.isObject()) continue;
                    ObjectNode u = m.createObjectNode();
                    u.put("platform",   item.path("platform").asText());
                    u.put("uploadedAt", item.path("uploadedAt").asText(""));
                    u.put("url",        item.path("url").asText(""));
                    u.put("title",      item.path("title").asText(""));
                    list.add(u);
                }
                if (!list.isEmpty()) byFile.put(e.getKey(), list);
            });
            // Sort videos by latest upload descending
            ArrayNode result = m.createArrayNode();
            byFile.entrySet().stream()
                .sorted((a, b) -> {
                    String latA = a.getValue().stream().map(n -> n.path("uploadedAt").asText("")).max(String::compareTo).orElse("");
                    String latB = b.getValue().stream().map(n -> n.path("uploadedAt").asText("")).max(String::compareTo).orElse("");
                    return latB.compareTo(latA);
                })
                .forEach(e -> {
                    ObjectNode row = m.createObjectNode();
                    row.put("videoFile", e.getKey());
                    String latestAt = e.getValue().stream().map(n -> n.path("uploadedAt").asText("")).max(String::compareTo).orElse("");
                    row.put("latestAt", latestAt);
                    String title = e.getValue().stream().map(n -> n.path("title").asText("")).filter(t -> !t.isEmpty()).findFirst().orElse("");
                    row.put("title", title);
                    row.put("uploadCount", e.getValue().size());
                    // Sort individual uploads latest first
                    ArrayNode uploads = m.createArrayNode();
                    e.getValue().stream()
                        .sorted((a, b) -> b.path("uploadedAt").asText("").compareTo(a.path("uploadedAt").asText("")))
                        .forEach(uploads::add);
                    row.set("uploads", uploads);
                    result.add(row);
                });
            return m.writeValueAsString(result);
        } catch (Exception e) { return "[]"; }
    }

    // ── /api/downloads ────────────────────────────────────────────────────────
    private static String downloadsJson() {
        try {
            ObjectMapper m = new ObjectMapper();
            ArrayNode result = m.createArrayNode();
            // file -> list of {platform, url} objects
            Map<String, List<ObjectNode>> uploadedPlatforms = new HashMap<>();
            Path logPath = Path.of(LOG_FILE);
            if (Files.exists(logPath)) {
                JsonNode log = m.readTree(logPath.toFile());
                log.path("uploads").fields().forEachRemaining(e -> {
                    List<ObjectNode> entries = new ArrayList<>();
                    for (JsonNode item : e.getValue()) {
                        String p = item.isTextual() ? item.asText() : item.path("platform").asText();
                        if (p.isEmpty()) continue;
                        ObjectNode pu = m.createObjectNode();
                        pu.put("platform", p);
                        pu.put("url", item.path("url").asText(""));
                        entries.add(pu);
                    }
                    uploadedPlatforms.put(e.getKey(), entries);
                });
            }
            for (String source : List.of("bluesky", "dailymotion", "reddit", "twitch")) {
                Path meta = Path.of("./media/viral-reels/" + source + "/metadata.json");
                if (!Files.exists(meta)) continue;
                for (JsonNode v : m.readTree(meta.toFile())) {
                    ObjectNode entry = m.createObjectNode();
                    String file = v.path("downloadedFile").asText("");
                    String handle = v.path("author").path("handle").asText("");
                    String postId = v.path("postId").asText("");
                    // Source URL: original post on its platform
                    String sourceUrl = source.equals("bluesky")
                        ? "https://bsky.app/profile/" + handle + "/post/" + postId
                        : source.equals("twitch")
                        ? "https://clips.twitch.tv/" + postId
                        : v.path("videoUrl").asText("");
                    entry.put("source",       source);
                    entry.put("sourceUrl",    sourceUrl);
                    entry.put("videoFile",    file);
                    entry.put("downloadedAt", v.path("downloadedAt").asText(""));
                    entry.put("title",        v.path("title").asText(""));
                    entry.put("description",  v.path("description").asText(""));
                    entry.put("author",       v.path("author").path("displayName").asText(handle));
                    entry.put("likes",        v.path("engagement").path("likes").asInt(0));
                    entry.put("reposts",      v.path("engagement").path("reposts").asInt(0));
                    entry.put("views",        v.path("engagement").path("views").asInt(0));
                    List<ObjectNode> plats = uploadedPlatforms.getOrDefault(file, List.of());
                    entry.put("uploaded", !plats.isEmpty());
                    ArrayNode platsArr = m.createArrayNode();
                    plats.forEach(platsArr::add);
                    entry.set("uploadedTo", platsArr);
                    result.add(entry);
                }
            }
            return m.writeValueAsString(result);
        } catch (Exception e) { return "[]"; }
    }

    // ── /api/failures ─────────────────────────────────────────────────────────
    private static String failuresJson() {
        try {
            Path p = Path.of(LOG_FILE);
            if (!Files.exists(p)) return "[]";
            ObjectMapper m = new ObjectMapper();
            ArrayNode result = m.createArrayNode();
            m.readTree(p.toFile()).path("failures").fields().forEachRemaining(e -> {
                for (JsonNode item : e.getValue()) {
                    ObjectNode u = m.createObjectNode();
                    u.put("videoFile", e.getKey());
                    u.put("platform",  item.path("platform").asText());
                    u.put("failedAt",  item.path("failedAt").asText(""));
                    u.put("title",     item.path("title").asText(""));
                    u.put("error",     item.path("error").asText("unknown"));
                    result.add(u);
                }
            });
            return m.writeValueAsString(result);
        } catch (Exception e) { return "[]"; }
    }

    // ── /api/activity — merged uploads + failures, grouped by local date ──────
    private static String activityJson() {
        try {
            ObjectMapper m = new ObjectMapper();
            Path logPath = Path.of(LOG_FILE);
            if (!Files.exists(logPath)) return "[]";
            JsonNode log = m.readTree(logPath.toFile());

            Map<String, List<ObjectNode>> byDate = new TreeMap<>(Comparator.reverseOrder());

            // Successful uploads
            log.path("uploads").fields().forEachRemaining(e -> {
                String file = e.getKey();
                for (JsonNode item : e.getValue()) {
                    if (!item.isObject()) continue;
                    String at = item.path("uploadedAt").asText("");
                    String date = localDateOf(at);
                    ObjectNode a = m.createObjectNode();
                    a.put("videoFile", file);
                    a.put("platform",  item.path("platform").asText());
                    a.put("title",     item.path("title").asText(""));
                    a.put("status",    "success");
                    a.put("url",       item.path("url").asText(""));
                    a.put("at",        at);
                    a.put("error",     "");
                    byDate.computeIfAbsent(date, k -> new ArrayList<>()).add(a);
                }
            });

            // Failed uploads
            log.path("failures").fields().forEachRemaining(e -> {
                String file = e.getKey();
                for (JsonNode item : e.getValue()) {
                    String at = item.path("failedAt").asText("");
                    String date = localDateOf(at);
                    ObjectNode a = m.createObjectNode();
                    a.put("videoFile", file);
                    a.put("platform",  item.path("platform").asText());
                    a.put("title",     item.path("title").asText(""));
                    a.put("status",    "failed");
                    a.put("url",       "");
                    a.put("at",        at);
                    a.put("error",     item.path("error").asText("unknown error"));
                    byDate.computeIfAbsent(date, k -> new ArrayList<>()).add(a);
                }
            });

            ArrayNode result = m.createArrayNode();
            byDate.forEach((date, list) -> {
                list.sort((a, b) -> b.path("at").asText().compareTo(a.path("at").asText()));
                ObjectNode g = m.createObjectNode();
                g.put("date", date);
                ArrayNode arr = m.createArrayNode(); list.forEach(arr::add);
                g.set("items", arr);
                result.add(g);
            });
            return m.writeValueAsString(result);
        } catch (Exception e) { return "[]"; }
    }

    private static String localDateOf(String isoAt) {
        try { return java.time.Instant.parse(isoAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString(); }
        catch (Exception e) { return "unknown"; }
    }

    // ── /api/log ──────────────────────────────────────────────────────────────
    private static String logLines() {
        try {
            Path p = Path.of(RUN_LOG);
            if (!Files.exists(p)) return "\"(no log yet — run the pipeline first)\"";
            List<String> lines = Files.readAllLines(p);
            int from = Math.max(0, lines.size() - 300);
            return new ObjectMapper().writeValueAsString(String.join("\n", lines.subList(from, lines.size())));
        } catch (Exception e) { return "\"\""; }
    }

    // ── Cron / Run control ────────────────────────────────────────────────────
    private static String uid() {
        try { return new String(new ProcessBuilder("id","-u").start().getInputStream().readAllBytes()).trim(); }
        catch (Exception e) { return "501"; }
    }

    private static String cronStatus() {
        try {
            Process p = new ProcessBuilder("launchctl","list","com.generator.smartrun").start();
            boolean running = p.waitFor() == 0;
            return "{\"running\":" + running + "}";
        } catch (Exception e) { return "{\"running\":false}"; }
    }

    private static void cronStart() {
        try {
            String plist = System.getProperty("user.home") + "/Library/LaunchAgents/com.generator.smartrun.plist";
            new ProcessBuilder("launchctl","bootstrap","gui/"+uid(),plist).start().waitFor();
        } catch (Exception ignored) {}
    }

    private static void cronStop() {
        try {
            String plist = System.getProperty("user.home") + "/Library/LaunchAgents/com.generator.smartrun.plist";
            new ProcessBuilder("launchctl","bootout","gui/"+uid(),plist).start().waitFor();
        } catch (Exception ignored) {}
    }

    private static String runNow(String platforms, boolean forceBudget) {
        try {
            Path script = Path.of("./smart_run.sh").toAbsolutePath();
            ProcessBuilder pb = new ProcessBuilder("/bin/bash", script.toString());
            // Force Run bypasses budget but runs as scheduled (not manual) so all videos are processed
            // Run Now is manual — only 1 video processed
            if (!forceBudget) pb.environment().put("FORCE", "1");
            if (forceBudget)  pb.environment().put("FORCE_BUDGET", "1");
            if (platforms != null && !platforms.isEmpty())
                pb.environment().put("TARGET_PLATFORMS", java.net.URLDecoder.decode(platforms, StandardCharsets.UTF_8));
            pb.directory(script.getParent().toFile());
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectErrorStream(true);
            pb.start();
            return "{\"success\":true}";
        } catch (Exception e) { return "{\"success\":false,\"error\":\"" + e.getMessage() + "\"}"; }
    }

    private static String stopRun() {
        try {
            // Kill the pipeline Java processes (specific main classes — avoids killing the dashboard)
            new ProcessBuilder("pkill", "-TERM", "-f", "OrchestratorMain").start().waitFor();
            new ProcessBuilder("pkill", "-TERM", "-f", "DownloadMain").start().waitFor();
            // Kill the shell wrapper so it doesn't re-spawn
            new ProcessBuilder("pkill", "-TERM", "-f", "smart_run.sh").start().waitFor();
            // Remove lock file immediately so the UI reflects stopped state
            Files.deleteIfExists(Path.of("./media/.run_lock"));
            return "{\"success\":true}";
        } catch (Exception e) { return "{\"success\":false,\"error\":\"" + e.getMessage() + "\"}"; }
    }

    // ── HTML ──────────────────────────────────────────────────────────────────
    private static String dashboardHtml() {
        return """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Upload Dashboard</title>
<style>
*{box-sizing:border-box;margin:0;padding:0}
body{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;background:#0d1117;color:#c9d1d9;min-height:100vh;font-size:14px}

/* Header */
.hdr{background:#161b22;border-bottom:1px solid #30363d;padding:12px 20px;display:flex;align-items:center;gap:12px}
.hdr h1{font-size:16px;font-weight:700;color:#f0f6fc;flex:1}
.hdr .ts{font-size:11px;color:#8b949e}
.btn{background:#238636;color:#fff;border:none;padding:6px 14px;border-radius:6px;cursor:pointer;font-size:12px;font-weight:500}
.btn:hover{background:#2ea043}
.btn-sm{background:#21262d;color:#c9d1d9;border:1px solid #30363d;padding:4px 10px;border-radius:5px;cursor:pointer;font-size:11px}
.btn-sm:hover{background:#30363d}.btn:disabled,.btn-sm:disabled{opacity:0.45;cursor:not-allowed;pointer-events:none}

/* Stats bar */
.stats{display:grid;grid-template-columns:repeat(auto-fit,minmax(110px,1fr));gap:1px;background:#30363d;border-bottom:1px solid #30363d}
.stat{background:#161b22;padding:12px 16px}
.stat .lbl{font-size:10px;color:#8b949e;text-transform:uppercase;letter-spacing:.06em;margin-bottom:4px}
.stat .val{font-size:26px;font-weight:700;color:#f0f6fc;line-height:1}
.stat .sub{font-size:10px;color:#8b949e;margin-top:3px}
.stat.warn .val{color:#f85149}
.stat.ok .val{color:#3fb950}

/* Platform progress section */
.progress-section{background:#161b22;border-bottom:1px solid #30363d;padding:12px 20px}
.progress-section .title{font-size:11px;color:#8b949e;text-transform:uppercase;letter-spacing:.06em;margin-bottom:10px}
.platforms-grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(200px,1fr));gap:8px}
.plat-progress{background:#0d1117;border:1px solid #21262d;border-radius:8px;padding:10px 12px}
.plat-over-budget{border-color:#e3b341 !important}
.plat-exact-budget{border-color:#388bfd !important}
.plat-hdr{display:flex;align-items:center;justify-content:space-between;margin-bottom:6px}
.plat-name{font-size:12px;font-weight:600;text-transform:capitalize}
.plat-count{font-size:11px;color:#8b949e}
.bar-bg{background:#21262d;border-radius:4px;height:6px;overflow:hidden;display:flex}
.bar-ok{height:100%;background:#3fb950;transition:width .3s}
.bar-fail{height:100%;background:#f85149;transition:width .3s}

/* Run status bar */
.run-status{background:#161b22;border-bottom:1px solid #30363d;padding:8px 20px;display:flex;align-items:center;gap:16px;font-size:12px;color:#8b949e}
.run-dot{width:8px;height:8px;border-radius:50%;background:#3fb950;display:inline-block;margin-right:6px;animation:pulse 2s infinite}
@keyframes pulse{0%,100%{opacity:1}50%{opacity:.4}}
.run-dot.idle{background:#8b949e;animation:none}
/* Platform selector */
.plat-select-bar{background:#0d1117;border-bottom:1px solid #21262d;padding:6px 20px;display:flex;align-items:center;flex-wrap:wrap;gap:5px;min-height:32px}
.psel-label{font-size:10px;color:#484f58;text-transform:uppercase;letter-spacing:.06em;flex-shrink:0;margin-right:4px}
.psel-btn{font-size:10px;padding:2px 9px;border-radius:10px;cursor:pointer;font-weight:500;transition:all .15s;outline:none}

/* Tabs */
.tabs{background:#161b22;border-bottom:1px solid #30363d;padding:0 16px;display:flex;gap:0}
.tab{padding:10px 16px;cursor:pointer;font-size:13px;color:#8b949e;border-bottom:2px solid transparent;transition:color .15s;user-select:none}
.tab:hover{color:#c9d1d9}
.tab.active{color:#f0f6fc;border-bottom-color:#388bfd}
.tab .badge{background:#f8514933;color:#f85149;font-size:10px;padding:1px 5px;border-radius:8px;margin-left:4px;vertical-align:middle}
.tab .badge.green{background:#23863633;color:#3fb950}

/* Layout */
.layout{display:flex;height:calc(100vh - 218px);overflow:hidden}
.sidebar{width:175px;flex-shrink:0;background:#161b22;border-right:1px solid #30363d;padding:12px 8px;overflow-y:auto;display:flex;flex-direction:column;gap:2px}
.stitle{font-size:10px;color:#8b949e;text-transform:uppercase;letter-spacing:.08em;padding:0 8px;margin-bottom:6px}
.fbtn{display:flex;align-items:center;gap:7px;padding:6px 8px;border-radius:6px;cursor:pointer;font-size:12px;user-select:none;border:1px solid transparent;transition:background .1s}
.fbtn:hover{background:#21262d}
.fbtn.active{background:#21262d;border-color:#388bfd44}
.fdot{width:8px;height:8px;border-radius:50%;flex-shrink:0}
.fcnt{margin-left:auto;font-size:10px;color:#8b949e;background:#0d1117;padding:1px 5px;border-radius:8px}

/* Main content */
.main{flex:1;overflow-y:auto;padding:20px}

/* Day group */
.day-group{margin-bottom:28px}
.day-hdr{display:flex;align-items:center;gap:10px;margin-bottom:10px;padding-bottom:8px;border-bottom:1px solid #21262d}
.day-date{font-size:14px;font-weight:600;color:#f0f6fc}
.day-cnt{font-size:11px;color:#8b949e;background:#21262d;padding:2px 8px;border-radius:10px}
.day-plats{display:flex;gap:4px;margin-left:auto;flex-wrap:wrap}
.day-plat-badge{font-size:10px;padding:2px 7px;border-radius:10px;font-weight:500}

/* Cards */
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(290px,1fr));gap:10px}
.card{background:#161b22;border:1px solid #30363d;border-radius:10px;padding:12px 14px;transition:border-color .15s}
.card:hover{border-color:#484f58}
.card.fail-card{border-left:3px solid #f85149}
.card-top{display:flex;align-items:center;justify-content:space-between;margin-bottom:8px}
.badge{font-size:11px;font-weight:600;padding:3px 9px;border-radius:12px;text-transform:uppercase;letter-spacing:.03em}
.ctime{font-size:11px;color:#8b949e}
.ctitle{font-size:13px;font-weight:600;color:#f0f6fc;margin-bottom:5px;line-height:1.4}
.cdesc{font-size:11px;color:#8b949e;line-height:1.5;margin-bottom:6px;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.ctags{font-size:11px;color:#388bfd;margin-bottom:8px}
.cerr{font-size:11px;color:#f85149;background:#f8514910;padding:5px 8px;border-radius:5px;margin-bottom:8px;line-height:1.4;word-break:break-word}
.cfooter{display:flex;align-items:center;justify-content:space-between;gap:6px;margin-top:6px}
.cfile{font-size:10px;color:#484f58;font-family:monospace;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:150px}
.clink{font-size:11px;color:#388bfd;border:1px solid #388bfd44;padding:3px 8px;border-radius:5px;flex-shrink:0;text-decoration:none}
.clink:hover{background:#388bfd22}
.ceng{font-size:11px;color:#8b949e;display:flex;gap:8px;margin-top:4px;margin-bottom:6px}
.uploaded-plats{display:flex;gap:3px;flex-wrap:wrap;margin-top:5px}
.uplat{font-size:10px;padding:1px 6px;border-radius:8px}

/* Timeline (Today tab) */
.timeline{position:relative;padding-left:20px}
.tl-item{position:relative;margin-bottom:14px;padding-left:16px;border-left:2px solid #21262d}
.tl-item:last-child{border-left-color:transparent}
.tl-dot{position:absolute;left:-5px;top:4px;width:8px;height:8px;border-radius:50%;border:2px solid #0d1117}

/* Log */
.log-wrap{background:#010409;border:1px solid #21262d;border-radius:8px;padding:14px;height:calc(100vh - 250px);overflow-y:auto;font-family:'SFMono-Regular',Consolas,monospace;font-size:11px;line-height:1.65;color:#8b949e;white-space:pre-wrap;word-break:break-all}
.log-hdr{display:flex;align-items:center;gap:8px;margin-bottom:10px}
.log-search{background:#21262d;border:1px solid #30363d;color:#c9d1d9;padding:5px 10px;border-radius:5px;font-size:12px;width:220px;outline:none}
.log-search:focus{border-color:#388bfd}
span.ok{color:#3fb950}
span.fail-line{color:#f85149}
span.sep{color:#388bfd}
span.warn{color:#e3b341}
span.dim{color:#484f58}

/* History rows */
.history-row{background:#161b22;border:1px solid #30363d;border-radius:8px;padding:10px 14px;margin-bottom:8px;transition:border-color .15s}
.history-row:hover{border-color:#484f58}
.history-meta{display:flex;align-items:center;gap:8px;margin-bottom:5px}
.history-fname{font-family:monospace;font-size:10px;color:#484f58;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:60%}
.history-ts{font-size:10px;color:#8b949e;margin-left:auto;flex-shrink:0}
.history-title{font-size:13px;font-weight:600;color:#f0f6fc;margin-bottom:7px;line-height:1.4}
.history-plats{display:flex;gap:5px;flex-wrap:wrap}
.plat-upload-badge{font-size:10px;padding:3px 9px;border-radius:10px;font-weight:500;text-decoration:none;display:inline-flex;align-items:center;gap:3px;transition:opacity .15s}
.plat-upload-badge:hover{opacity:.75}

/* 3-column layout */
.history-cols{display:grid;grid-template-columns:1fr 1fr 1fr;gap:12px;align-items:start}
@media(max-width:900px){.history-cols{grid-template-columns:1fr 1fr}}
@media(max-width:600px){.history-cols{grid-template-columns:1fr}}
.history-col-hdr{font-size:10px;text-transform:uppercase;letter-spacing:.07em;margin-bottom:8px;padding-bottom:4px;border-bottom:1px solid #21262d}

/* Date filter chips */
.date-filter{display:flex;flex-wrap:wrap;gap:5px;margin-bottom:10px}
.date-chip{font-size:11px;padding:2px 9px;border-radius:10px;background:#21262d;color:#8b949e;cursor:pointer;border:1px solid #30363d;transition:all .15s}
.date-chip:hover{border-color:#484f58;color:#c9d1d9}
.date-chip.active{background:#388bfd22;border-color:#388bfd;color:#79c0ff}

/* Empty */
.empty{text-align:center;padding:60px 20px;color:#8b949e}
.empty h2{font-size:15px;font-weight:600;margin-bottom:6px;color:#c9d1d9}

::-webkit-scrollbar{width:5px}
::-webkit-scrollbar-track{background:transparent}
::-webkit-scrollbar-thumb{background:#30363d;border-radius:3px}
</style>
</head>
<body>

<div class="hdr">
  <h1>📊 Upload Dashboard</h1>
  <span class="ts" id="ts"></span>
  <button class="btn" onclick="refreshAll()">↻ Refresh</button>
</div>

<div class="stats">
  <div class="stat"><div class="lbl">Today</div><div class="val" id="sToday">—</div><div class="sub">uploads</div></div>
  <div class="stat"><div class="lbl">This Week</div><div class="val" id="sWeek">—</div><div class="sub">uploads</div></div>
  <div class="stat"><div class="lbl">All Time</div><div class="val" id="sAll">—</div><div class="sub">uploads</div></div>
  <div class="stat warn"><div class="lbl">Failures</div><div class="val" id="sFail">—</div><div class="sub">total</div></div>
  <div class="stat"><div class="lbl">Runs Today</div><div class="val" id="sRuns">—</div><div class="sub" id="sRunsSub">of 3</div></div>
  <div class="stat"><div class="lbl">Next Run</div><div class="val" id="sNext" style="font-size:18px">—</div><div class="sub" id="sNextLbl">scheduled</div></div>
</div>

<div class="progress-section">
  <div class="title">Daily Platform Budget</div>
  <div id="platformProgress"></div>
</div>

<div class="run-status">
  <span class="run-dot idle" id="runDot"></span>
  <span id="runStatus">Loading...</span>
  <div style="margin-left:auto;display:flex;align-items:center;gap:8px">
    <span id="cronBadge" style="font-size:11px;padding:3px 10px;border-radius:10px;font-weight:600">checking...</span>
    <button class="btn-sm" id="cronToggle" onclick="toggleCron()">...</button>
    <button class="btn" style="background:#238636;padding:6px 14px;font-size:12px" onclick="triggerRunNow(false)" id="runNowBtn">▶ Run Now</button>
    <button class="btn" style="background:#9a3d0c;padding:6px 14px;font-size:12px;border:1px solid #e3b34155" onclick="triggerRunNow(true)" id="forceRunBtn" title="Ignore daily budget limits">⚡ Force Run</button>
    <button class="btn" style="background:#da3633;padding:6px 14px;font-size:12px" onclick="stopRun()" id="stopRunBtn" title="Kill the current run" disabled>■ Stop</button>
  </div>
</div>
<div class="plat-select-bar" id="platSelectBar"></div>

<div class="tabs">
  <div class="tab active" onclick="switchTab('today',this)">Today</div>
  <div class="tab" onclick="switchTab('uploads',this)" id="tabUploads">Uploads</div>
  <div class="tab" onclick="switchTab('downloads',this)">Downloads</div>
  <div class="tab" onclick="switchTab('failures',this)" id="tabFailures">Failures</div>
  <div class="tab" onclick="switchTab('history',this)">History</div>
  <div class="tab" onclick="switchTab('log',this)">Log</div>
</div>

<div class="layout">
  <div class="sidebar" id="sidebar"></div>
  <div class="main" id="main"><div class="empty"><p>Loading...</p></div></div>
</div>

<script>
const PC={'youtube-short':{bg:'#e3b34120',text:'#e3b341',dot:'#e3b341',domain:'youtube.com'},'youtube-video':{bg:'#ff630020',text:'#ff9966',dot:'#ff6300',domain:'youtube.com'},'instagram-reel':{bg:'#e1306c20',text:'#f48fb1',dot:'#e1306c',domain:'instagram.com'},'facebook-reel':{bg:'#1877f220',text:'#6ea8fe',dot:'#1877f2',domain:'facebook.com'},'facebook-video':{bg:'#2d6fd418',text:'#8db8f5',dot:'#2d6fd4',domain:'facebook.com'},dailymotion:{bg:'#4a80d420',text:'#7eb2ff',dot:'#4a80d4',domain:'dailymotion.com'},bluesky:{bg:'#0085ff20',text:'#79c0ff',dot:'#0085ff',domain:'bsky.app'},mastodon:{bg:'#6364ff20',text:'#b3b5ff',dot:'#6364ff',domain:'mastodon.social'}};
function pc(p){return PC[p.toLowerCase()]||{bg:'#8b949e20',text:'#c9d1d9',dot:'#8b949e',domain:''};}
function platIcon(p){const c=PC[p.toLowerCase()];if(!c||!c.domain)return'';return`<img src="https://www.google.com/s2/favicons?domain=${c.domain}&sz=16" width="13" height="13" style="border-radius:2px;vertical-align:middle;margin-right:4px;position:relative;top:-1px" onerror="this.style.display='none'">`;}
let D={uploads:[],history:[],downloads:[],failures:[],activity:[],stats:{}};
let activeTab='today';
let activeFilter=null;
let activeDateFilter=null;
let cronRunning=false;

function esc(s){if(!s)return'';return s.replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');}
function fmtTime(iso){if(!iso)return'';try{return new Date(iso).toLocaleTimeString([],{hour:'2-digit',minute:'2-digit'});}catch{return '';}}
function fmtDateTime(iso){if(!iso)return'';try{const d=new Date(iso);return d.toLocaleDateString([],{month:'short',day:'numeric'})+' '+d.toLocaleTimeString([],{hour:'2-digit',minute:'2-digit'});}catch{return '';}}
function fmtDate(d){if(!d||d==='unknown')return'Unknown';try{const dt=new Date(d+'T12:00:00');const t=new Date();t.setHours(0,0,0,0);const y=new Date(t);y.setDate(y.getDate()-1);if(dt>=t)return'Today';if(dt>=y)return'Yesterday';return dt.toLocaleDateString([],{weekday:'long',month:'short',day:'numeric'});}catch{return d;}}
function tags(h,n){if(!h)return'';return h.trim().split(/\\s+/).filter(Boolean).slice(0,n).join(' ');}
function fmtCountdown(ts){if(!ts)return'—';const diff=ts*1000-Date.now();if(diff<=0)return'soon';const h=Math.floor(diff/3600000);const m=Math.floor((diff%3600000)/60000);return h>0?h+'h '+m+'m':m+'m';}

async function updateCronStatus(){
  const r=await fetch('/api/cron/status').then(r=>r.json()).catch(()=>({running:false}));
  cronRunning=r.running;
  const badge=document.getElementById('cronBadge');
  const toggle=document.getElementById('cronToggle');
  if(r.running){
    badge.textContent='● Scheduler ON';badge.style.background='#23863633';badge.style.color='#3fb950';
    toggle.textContent='Stop Scheduler';toggle.style.cssText='background:#da3633;color:#fff;border:none;padding:4px 10px;border-radius:5px;cursor:pointer;font-size:11px';toggle.onclick=stopCron;
  } else {
    badge.textContent='○ Scheduler OFF';badge.style.background='#8b949e22';badge.style.color='#8b949e';
    toggle.textContent='Start Scheduler';toggle.style.cssText='background:#238636;color:#fff;border:none;padding:4px 10px;border-radius:5px;cursor:pointer;font-size:11px';toggle.onclick=startCron;
  }
  setManualRunsDisabled(r.running);
}

async function toggleCron(){}
async function startCron(){
  document.getElementById('cronToggle').textContent='Starting...';
  await fetch('/api/cron/start',{method:'POST'});
  await updateCronStatus();
}
async function stopCron(){
  document.getElementById('cronToggle').textContent='Stopping...';
  await fetch('/api/cron/stop',{method:'POST'});
  await updateCronStatus();
}
let selectedPlatforms=new Set();

function initPlatformSelect(){
  const bar=document.getElementById('platSelectBar');
  if(!bar) return;
  const plats=Object.keys(PC);
  const btns=plats.map(p=>{
    const c=pc(p);
    return`<button class="psel-btn" id="psel-${p}" onclick="togglePlatSel('${p}')"
      style="background:transparent;color:${c.text};border:1px solid ${c.dot}44"
    >${platIcon(p)}${p}</button>`;
  }).join('');
  bar.innerHTML=`<span class="psel-label">Force push to:</span>${btns}<span style="font-size:10px;color:#484f58;margin-left:6px" id="pselHint">select platforms to prioritise in Run Now</span>`;
}

function togglePlatSel(p){
  const btn=document.getElementById('psel-'+p);
  const c=pc(p);
  if(selectedPlatforms.has(p)){
    selectedPlatforms.delete(p);
    if(btn){btn.style.background='transparent';btn.style.borderColor=c.dot+'44';}
  } else {
    selectedPlatforms.add(p);
    if(btn){btn.style.background=c.bg;btn.style.borderColor=c.dot;}
  }
  const hint=document.getElementById('pselHint');
  if(hint) hint.textContent=selectedPlatforms.size>0?`${selectedPlatforms.size} platform${selectedPlatforms.size>1?'s':''} selected — Run Now will prioritise ${[...selectedPlatforms].join(', ')}`:'select platforms to prioritise in Run Now';
}

function setManualRunsDisabled(disabled){
  // Only disable Run Now when scheduler is ON — Force Run is always available
  const el=document.getElementById('runNowBtn');if(el)el.disabled=disabled;
  document.querySelectorAll('.psel-btn').forEach(b=>b.disabled=disabled);
}
function setRunControlsDisabled(disabled){
  const ids=['runNowBtn','forceRunBtn','cronToggle'];
  ids.forEach(id=>{const el=document.getElementById(id);if(el)el.disabled=disabled;});
  document.querySelectorAll('.psel-btn').forEach(b=>b.disabled=disabled);
  // When re-enabling after a run: keep Run Now/Force Run disabled if scheduler is still on
  if(!disabled) setManualRunsDisabled(cronRunning);
}

async function stopRun(){
  const btn=document.getElementById('stopRunBtn');
  if(btn){btn.textContent='Stopping...';btn.disabled=true;}
  await fetch('/api/run/stop',{method:'POST'});
  setTimeout(refreshAll,1500);
}

async function triggerRunNow(force=false){
  setRunControlsDisabled(true);
  const btn=document.getElementById(force?'forceRunBtn':'runNowBtn');
  if(btn) btn.textContent=force?'⚡ Force Run in progress...':'▶ Running...';
  const plats=[...selectedPlatforms].join(',');
  let url='/api/run';
  const params=[];
  if(plats) params.push('platforms='+encodeURIComponent(plats));
  if(force) params.push('force_budget=1');
  if(params.length) url+='?'+params.join('&');
  await fetch(url,{method:'POST'});
  switchTab('log',document.querySelector('.tab:last-child'));
  renderLog();
  setTimeout(refreshAll,5000);
}

async function refreshAll(){
  const[up,hi,dl,fa,ac,st]=await Promise.all([
    fetch('/api/uploads').then(r=>r.json()).catch(()=>[]),
    fetch('/api/history').then(r=>r.json()).catch(()=>[]),
    fetch('/api/downloads').then(r=>r.json()).catch(()=>[]),
    fetch('/api/failures').then(r=>r.json()).catch(()=>[]),
    fetch('/api/activity').then(r=>r.json()).catch(()=>[]),
    fetch('/api/stats').then(r=>r.json()).catch(()=>({}))
  ]);
  D={uploads:up,history:hi,downloads:dl,failures:fa,activity:ac,stats:st};
  document.getElementById('ts').textContent='Updated '+new Date().toLocaleTimeString();
  updateStats();
  updateProgress();
  updateRunStatus();
  render();
}

function updateStats(){
  const s=D.stats;
  document.getElementById('sToday').textContent=s.totalToday??'—';
  document.getElementById('sWeek').textContent=s.totalWeek??'—';
  document.getElementById('sAll').textContent=s.totalAll??'—';
  document.getElementById('sFail').textContent=s.failures??'—';
  document.getElementById('sRuns').textContent=(s.runsToday??'—');
  document.getElementById('sNext').textContent=cronRunning&&s.nextRunTs?fmtCountdown(s.nextRunTs):'—';
  document.getElementById('sNextLbl').textContent=cronRunning?'next run':'scheduler';
  // failure badge on Failures tab
  const tabFail=document.getElementById('tabFailures');
  if(tabFail) tabFail.innerHTML='Failures'+(s.failures>0?` <span class="badge">${s.failures}</span>`:'');
}

function updateProgress(){
  const limits=D.stats.limits||{};
  const counts=D.stats.todayCounts||{};
  const fails=D.stats.todayFailCounts||{};
  const sequence=D.stats.todaySequence||{};

  const shortPlats=['youtube-short','instagram-reel','facebook-reel'];
  const vidPlats=['youtube-video','facebook-video','dailymotion','bluesky','mastodon'];

  function platCard(p){
    const lim=limits[p]||1;
    const ok=counts[p]||0;
    const bad=fails[p]||0;
    const over=ok>lim;
    const exact=ok===lim;
    const c=pc(p);
    const successColor=over?'#e3b341':exact?'#388bfd':'#3fb950';
    const cardStyle=bad>0?'border-color:#f8514933':'';
    const cardClass='plat-progress'+(over?' plat-over-budget':exact?' plat-exact-budget':'');
    const label=bad>0?`${ok}✓ ${bad}✗ /${lim}`:ok>0?`${ok}/${lim}`:`0/${lim}`;
    const labelColor=over?'#e3b341':exact?'#388bfd':bad>0?'#f85149':'#8b949e';
    // Build per-slot bar: sequence slots + empty slots up to lim (+ overflow slots)
    const seq=sequence[p]||[];
    const totalSlots=Math.max(lim,seq.length);
    const slotHtml=Array.from({length:totalSlots},(_,i)=>{
      const s=seq[i];
      const bg=!s?'#21262d':s==='fail'?'#f85149':i>=lim?'#b08800':successColor;
      return`<div style="flex:1;height:100%;background:${bg};border-radius:2px;transition:background .3s"></div>`;
    }).join('<div style="width:2px;flex-shrink:0"></div>');
    return`<div class="${cardClass}" style="${cardStyle}">
  <div class="plat-hdr"><span class="plat-name"><a href="https://${c.domain}" target="_blank" style="color:${c.text};text-decoration:none">${platIcon(p)}${p}</a></span><span class="plat-count" style="color:${labelColor}">${label}</span></div>
  <div class="bar-bg" style="padding:1px;gap:0">${slotHtml}</div>
</div>`;
  }

  const shortHtml=shortPlats.filter(p=>p in limits).map(platCard).join('');
  const vidHtml=vidPlats.filter(p=>p in limits).map(platCard).join('');

  document.getElementById('platformProgress').innerHTML=`
<div style="margin-bottom:10px">
  <div style="font-size:10px;color:#e3b341;text-transform:uppercase;letter-spacing:.08em;margin-bottom:6px;font-weight:600">&#9889; Short Form &middot; Reels</div>
  <div class="platforms-grid">${shortHtml}</div>
</div>
<div>
  <div style="font-size:10px;color:#79c0ff;text-transform:uppercase;letter-spacing:.08em;margin-bottom:6px;font-weight:600">&#9654; Long Form &middot; Videos</div>
  <div class="platforms-grid">${vidHtml}</div>
</div>`;
}

function updateRunStatus(){
  const s=D.stats;
  const dot=document.getElementById('runDot');
  const status=document.getElementById('runStatus');

  const stopBtn=document.getElementById('stopRunBtn');
  // Active run — disable all controls while running, enable Stop button
  if(s.runState&&s.runState.startsWith('running')){
    dot.className='run-dot';
    const type=s.runState==='running-manual'?'Manual':s.runState==='running-force'?'Force':'Scheduled';
    const color=s.runState==='running-force'?'#e3b341':'#3fb950';
    status.innerHTML=`<strong style="color:${color}">▶ ${type} run in progress…</strong>`;
    setRunControlsDisabled(true);
    if(stopBtn){stopBtn.textContent='■ Stop';stopBtn.disabled=false;}
    return;
  }
  // Run finished — disable Stop, restore button labels
  if(stopBtn) stopBtn.disabled=true;
  const runNow=document.getElementById('runNowBtn');
  const forceRun=document.getElementById('forceRunBtn');
  if(runNow)  runNow.textContent='▶ Run Now';
  if(forceRun)forceRun.textContent='⚡ Force Run';
  setRunControlsDisabled(false);

  // All budgets full?
  const limits=s.limits||{};
  const counts=s.todayCounts||{};
  const allFull=Object.keys(limits).length>0&&Object.keys(limits).every(p=>(counts[p]||0)>=limits[p]);
  if(allFull){
    dot.className='run-dot idle';
    status.innerHTML=`<span style="color:#e3b341">✓ All platform budgets filled for today — next fresh batch tomorrow</span>`;
    return;
  }

  if(!s.lastRunTs){
    dot.className='run-dot idle';
    status.textContent='No runs yet today — scheduler runs 24/7, next check within the hour';
    return;
  }

  const diff=Date.now()-s.lastRunTs*1000;
  const minsAgo=Math.floor(diff/60000);
  const lastStr=minsAgo<2?'just now':minsAgo<60?`${minsAgo}m ago`:`${Math.floor(minsAgo/60)}h ${minsAgo%60}m ago`;
  dot.className='run-dot idle';
  const runParts=[];
  if((s.runsScheduled||0)>0) runParts.push(`${s.runsScheduled} scheduled`);
  if((s.runsManual||0)>0)    runParts.push(`${s.runsManual} manual`);
  if((s.runsForce||0)>0)     runParts.push(`${s.runsForce} force`);
  const runPart=runParts.length>0?runParts.join(' · ')+' today':`${s.runsToday||0} run${(s.runsToday||0)!==1?'s':''} today`;
  if(cronRunning){
    const nextStr=s.nextRunTs?fmtCountdown(s.nextRunTs):'soon';
    status.textContent=`Last run ${lastStr} · Next run in ${nextStr} · ${runPart}`;
  } else {
    status.textContent=`Last run ${lastStr} · Scheduler OFF · ${runPart}`;
  }
}

function switchTab(tab,el){
  activeTab=tab;activeFilter=null;activeDateFilter=null;activeUploadDateFilter=null;activeDownloadDateFilter=null;activeFailureDateFilter=null;
  document.querySelectorAll('.tab').forEach(t=>t.classList.remove('active'));
  el.classList.add('active');
  render();
}

function render(){
  if(activeTab==='today') renderToday();
  else if(activeTab==='uploads') renderUploads();
  else if(activeTab==='downloads') renderDownloads();
  else if(activeTab==='failures') renderFailures();
  else if(activeTab==='history') renderHistory();
  else renderLog();
}

// ── TODAY ────────────────────────────────────────────────────────────────────
function renderToday(){
  const today=new Date().toLocaleDateString('en-CA');
  const todayGroup=D.uploads.find(g=>g.date===today);
  const todayUploads=todayGroup?todayGroup.uploads:[];

  // Today's downloads
  const todayDownloads=D.downloads.filter(d=>{
    if(!d.downloadedAt) return false;
    try{return new Date(d.downloadedAt).toLocaleDateString('en-CA')===today;}catch{return false;}
  });

  // Group uploads by videoFile
  const byFile={};
  todayUploads.forEach(u=>{
    if(!byFile[u.videoFile]) byFile[u.videoFile]={videoFile:u.videoFile,title:u.title||'',uploads:[]};
    byFile[u.videoFile].uploads.push(u);
  });
  const videos=Object.values(byFile).sort((a,b)=>{
    const la=a.uploads.map(u=>u.uploadedAt).sort().pop()||'';
    const lb=b.uploads.map(u=>u.uploadedAt).sort().pop()||'';
    return lb.localeCompare(la);
  });

  // Sidebar: platform filter
  const counts={};
  todayUploads.forEach(u=>{counts[u.platform]=(counts[u.platform]||0)+1;});
  let s='<div class="stitle">Platform</div>';
  s+=`<div class="fbtn${activeFilter===null?' active':''}" onclick="activeFilter=null;renderToday()"><span class="fdot" style="background:#8b949e"></span>All<span class="fcnt">${videos.length}</span></div>`;
  Object.entries(counts).sort((a,b)=>b[1]-a[1]).forEach(([p,c])=>{const cl=pc(p);s+=`<div class="fbtn${activeFilter===p?' active':''}" onclick="activeFilter='${p}';renderToday()">${platIcon(p)}<span class="fdot" style="background:${cl.dot}"></span>${p}<span class="fcnt">${c}</span></div>`;});
  document.getElementById('sidebar').innerHTML=s;

  const filteredVideos=activeFilter?videos.filter(v=>v.uploads.some(u=>u.platform===activeFilter)):videos;
  const filteredDls=activeFilter?todayDownloads.filter(d=>(d.uploadedTo||[]).some(p=>p.platform===activeFilter)):todayDownloads;

  if(!filteredVideos.length&&!filteredDls.length){
    document.getElementById('main').innerHTML='<div class="empty"><h2>No activity today yet</h2><p>The pipeline will run automatically, or use Run Now.</p></div>';
    return;
  }

  // Downloads column — card grid
  const dlCards=filteredDls.map(d=>{
    const srcDot=d.source==='bluesky'?'#0085ff':'#4a80d4';
    const srcText=d.source==='bluesky'?'#79c0ff':'#7eb2ff';
    const srcBadge=d.sourceUrl
      ?`<a href="${esc(d.sourceUrl)}" target="_blank" class="badge" style="background:${srcDot}22;color:${srcText};text-decoration:none">${d.source} ↗</a>`
      :`<span class="badge" style="background:${srcDot}22;color:${srcText}">${d.source}</span>`;
    const platBadges=(d.uploadedTo||[]).map(pu=>{
      const p=pu.platform||pu; const c=pc(p);
      return pu.url
        ?`<a href="${esc(pu.url)}" target="_blank" class="uplat" style="background:${c.bg};color:${c.text};text-decoration:none">${platIcon(p)}${esc(p)} ↗</a>`
        :`<span class="uplat" style="background:${c.bg};color:${c.text}">${platIcon(p)}${esc(p)}</span>`;
    }).join('');
    return`<div class="card">
  <div class="card-top">${srcBadge}<span class="ctime">${fmtTime(d.downloadedAt)}</span></div>
  ${d.title?`<div class="ctitle">${esc(d.title)}</div>`:'<div class="ctitle" style="color:#484f58">No title</div>'}
  ${d.author?`<div style="font-size:11px;color:#8b949e;margin-bottom:5px">👤 ${esc(d.author)}</div>`:''}
  <div class="ceng">${d.likes?`❤️ ${d.likes.toLocaleString()}`:''}${d.reposts?` 🔁 ${d.reposts.toLocaleString()}`:''}${d.views?` 👁 ${d.views.toLocaleString()}`:''}</div>
  <div class="cfooter"><span class="cfile">${esc(d.videoFile)}</span>${d.uploaded?'<span style="font-size:10px;color:#3fb950;flex-shrink:0">✓</span>':'<span style="font-size:10px;color:#8b949e;flex-shrink:0">pending</span>'}</div>
  ${platBadges?`<div class="uploaded-plats">${platBadges}</div>`:''}
</div>`;
  }).join('');

  // Uploads column (successes) and Failures column (separate)
  const todayActivity=(D.activity.find(g=>g.date===today)||{items:[]}).items;
  const todayFailed=todayActivity.filter(i=>i.status==='failed'&&(!activeFilter||i.platform===activeFilter));

  const uploadCards=filteredVideos.map(v=>{
    const show=activeFilter?v.uploads.filter(u=>u.platform===activeFilter):v.uploads;
    const badges=show.map(u=>{
      const c=pc(u.platform);
      return u.url
        ?`<a class="plat-upload-badge" href="${esc(u.url)}" target="_blank" title="${fmtTime(u.uploadedAt)}" style="background:${c.bg};color:${c.text}">${platIcon(u.platform)}${esc(u.platform)}</a>`
        :`<span class="plat-upload-badge" title="${fmtTime(u.uploadedAt)}" style="background:${c.bg};color:${c.text}">${platIcon(u.platform)}${esc(u.platform)}</span>`;
    }).join('');
    const lat=show.map(u=>u.uploadedAt).sort().pop()||'';
    return`<div class="card" style="border-color:#3fb95033">
  <div class="card-top"><span style="font-size:11px;color:#3fb950">✓ uploaded</span><span class="ctime">${fmtTime(lat)}</span></div>
  ${v.title?`<div class="ctitle">${esc(v.title)}</div>`:''}
  <div class="history-plats" style="margin-top:6px">${badges}</div>
  <div class="cfooter"><span class="cfile">${esc(v.videoFile)}</span></div>
</div>`;
  }).join('');

  const failedCards=todayFailed.map(i=>`<div class="card" style="border-left:3px solid #f85149">
  <div class="card-top"><span class="badge" style="background:#f8514922;color:#f85149">${platIcon(i.platform)}${esc(i.platform)}</span><span class="ctime">${fmtTime(i.at)}</span></div>
  ${i.title?`<div class="ctitle">${esc(i.title)}</div>`:''}
  <div class="cerr">⚠ ${esc(i.error)}</div>
  <div class="cfooter"><span class="cfile">${esc(i.videoFile)}</span></div>
</div>`).join('');

  document.getElementById('main').innerHTML=`<div>
  <div class="day-hdr" style="margin-bottom:14px">
    <span class="day-date">Today — ${new Date().toLocaleDateString([],{weekday:'long',month:'long',day:'numeric'})}</span>
    <span class="day-cnt">${filteredDls.length} downloaded · ${filteredVideos.length} uploaded · <span style="color:${todayFailed.length?'#f85149':'#8b949e'}">${todayFailed.length} failed</span></span>
  </div>
  <div class="history-cols">
    <div>
      <div class="history-col-hdr" style="color:#79c0ff99">↓ Downloaded (${filteredDls.length})</div>
      ${filteredDls.length?`<div class="grid">${dlCards}</div>`:'<div style="color:#484f58;font-size:12px;padding:8px 0">No downloads today</div>'}
    </div>
    <div>
      <div class="history-col-hdr" style="color:#3fb95099">↑ Uploaded (${filteredVideos.length})</div>
      ${filteredVideos.length?`<div class="grid">${uploadCards}</div>`:'<div style="color:#484f58;font-size:12px;padding:8px 0">No uploads yet</div>'}
    </div>
    <div>
      <div class="history-col-hdr" style="color:#f8514999">✗ Failed (${todayFailed.length})</div>
      ${todayFailed.length?`<div class="grid">${failedCards}</div>`:'<div style="color:#484f58;font-size:12px;padding:8px 0">No failures</div>'}
    </div>
  </div>
</div>`;
}

// ── HISTORY ──────────────────────────────────────────────────────────────────
function isoDate(iso){if(!iso)return'unknown';try{return new Date(iso).toLocaleDateString('en-CA');}catch{return iso.substring?iso.substring(0,10):'unknown';}}

function renderHistory(){
  // Sidebar: platform filter
  const allUploadItems=D.uploads.flatMap(g=>g.uploads);
  const counts={};
  allUploadItems.forEach(u=>{counts[u.platform]=(counts[u.platform]||0)+1;});
  let s='<div class="stitle">Platform</div>';
  s+=`<div class="fbtn${activeFilter===null?' active':''}" onclick="activeFilter=null;renderHistory()"><span class="fdot" style="background:#8b949e"></span>All<span class="fcnt">${allUploadItems.length}</span></div>`;
  Object.entries(counts).sort((a,b)=>b[1]-a[1]).forEach(([p,c])=>{const cl=pc(p);s+=`<div class="fbtn${activeFilter===p?' active':''}" onclick="activeFilter='${p}';renderHistory()">${platIcon(p)}<span class="fdot" style="background:${cl.dot}"></span>${p}<span class="fcnt">${c}</span></div>`;});
  document.getElementById('sidebar').innerHTML=s;

  // Build date map: date -> {uploadsByFile:{}, downloads:[]}
  const dateMap={};
  const ensureDate=d=>{if(!dateMap[d])dateMap[d]={uploadsByFile:{},downloads:[]};};

  D.uploads.forEach(group=>{
    group.uploads.forEach(u=>{
      const d=group.date||'unknown';
      ensureDate(d);
      const byFile=dateMap[d].uploadsByFile;
      if(!byFile[u.videoFile]) byFile[u.videoFile]={videoFile:u.videoFile,title:u.title||'',latestAt:u.uploadedAt||'',entries:[]};
      byFile[u.videoFile].entries.push(u);
      if((u.uploadedAt||'')>byFile[u.videoFile].latestAt) byFile[u.videoFile].latestAt=u.uploadedAt;
    });
  });

  D.downloads.forEach(d=>{
    const date=isoDate(d.downloadedAt);
    ensureDate(date);
    dateMap[date].downloads.push(d);
  });

  // Always include today in the date list even if no data yet
  const todayStr=new Date().toLocaleDateString('en-CA');
  if(!dateMap[todayStr]) dateMap[todayStr]={uploadsByFile:{},downloads:[]};
  const allDates=Object.keys(dateMap).filter(d=>d!=='unknown').sort().reverse();
  if(dateMap['unknown']) allDates.push('unknown');
  if(!allDates.length){document.getElementById('main').innerHTML='<div class="empty"><h2>No history yet</h2></div>';return;}

  // Date filter chips above content
  const chipHtml=`<div class="date-filter">
    <span class="date-chip${activeDateFilter===null?' active':''}" onclick="activeDateFilter=null;renderHistory()">All dates</span>
    ${allDates.filter(d=>d!=='unknown').map(d=>`<span class="date-chip${activeDateFilter===d?' active':''}" onclick="activeDateFilter='${d}';renderHistory()">${fmtDate(d)}</span>`).join('')}
  </div>`;

  const dates=activeDateFilter?[activeDateFilter]:allDates;

  const html=dates.map(date=>{
    const day=dateMap[date];
    if(!day) return'';

    // Left column: Downloads (filter by uploadedTo platform when filter active)
    const filteredDls=activeFilter
      ?day.downloads.filter(d=>(d.uploadedTo||[]).some(p=>p.platform===activeFilter))
      :day.downloads;
    const dlCards=filteredDls.map(d=>{
      const srcDot=d.source==='bluesky'?'#0085ff':d.source==='reddit'?'#ff4500':d.source==='twitch'?'#9146ff':'#4a80d4';
      const srcText=d.source==='bluesky'?'#79c0ff':d.source==='reddit'?'#ff6314':d.source==='twitch'?'#bf94ff':'#7eb2ff';
      const srcBadge=d.sourceUrl
        ?`<a href="${esc(d.sourceUrl)}" target="_blank" class="badge" style="background:${srcDot}22;color:${srcText};text-decoration:none">${d.source} ↗</a>`
        :`<span class="badge" style="background:${srcDot}22;color:${srcText}">${d.source}</span>`;
      const platBadges=(d.uploadedTo||[]).map(pu=>{
        const p=pu.platform||pu; const c=pc(p);
        return pu.url
          ?`<a href="${esc(pu.url)}" target="_blank" class="uplat" style="background:${c.bg};color:${c.text};text-decoration:none">${platIcon(p)}${esc(p)} ↗</a>`
          :`<span class="uplat" style="background:${c.bg};color:${c.text}">${platIcon(p)}${esc(p)}</span>`;
      }).join('');
      return`<div class="card">
  <div class="card-top">${srcBadge}<span class="ctime">${fmtTime(d.downloadedAt)}</span></div>
  ${d.title?`<div class="ctitle">${esc(d.title)}</div>`:'<div class="ctitle" style="color:#484f58">No title</div>'}
  ${d.description?`<div class="cdesc">${esc(d.description.substring(0,120))}${d.description.length>120?'…':''}</div>`:''}
  ${d.author?`<div style="font-size:11px;color:#8b949e;margin-bottom:5px">👤 ${esc(d.author)}</div>`:''}
  <div class="ceng">${d.likes?`❤️ ${d.likes.toLocaleString()}`:''}${d.reposts?` 🔁 ${d.reposts.toLocaleString()}`:''}${d.views?` 👁 ${d.views.toLocaleString()}`:''}</div>
  <div class="cfooter"><span class="cfile">${esc(d.videoFile)}</span>${d.uploaded?'<span style="font-size:10px;color:#3fb950;flex-shrink:0">✓</span>':'<span style="font-size:10px;color:#8b949e;flex-shrink:0">pending</span>'}</div>
  ${platBadges?`<div class="uploaded-plats">${platBadges}</div>`:''}
</div>`;
    }).join('');

    // Right column: Uploads — card grid
    const uploadVideos=Object.values(day.uploadsByFile);
    const filteredVideos=activeFilter
      ?uploadVideos.filter(v=>v.entries.some(u=>u.platform===activeFilter))
      :uploadVideos;
    filteredVideos.sort((a,b)=>b.latestAt.localeCompare(a.latestAt));

    const uploadCards=filteredVideos.map(v=>{
      const show=activeFilter?v.entries.filter(u=>u.platform===activeFilter):v.entries;
      const badges=show.map(u=>{
        const c=pc(u.platform);
        return u.url
          ?`<a class="plat-upload-badge" href="${esc(u.url)}" target="_blank" title="${fmtTime(u.uploadedAt)}" style="background:${c.bg};color:${c.text}">${platIcon(u.platform)}${esc(u.platform)}</a>`
          :`<span class="plat-upload-badge" title="${fmtTime(u.uploadedAt)}" style="background:${c.bg};color:${c.text}">${platIcon(u.platform)}${esc(u.platform)}</span>`;
      }).join('');
      return`<div class="card">
  <div class="card-top"><span style="font-size:11px;color:#3fb950">✓ uploaded</span><span class="ctime">${fmtTime(v.latestAt)}</span></div>
  ${v.title?`<div class="ctitle">${esc(v.title)}</div>`:''}
  <div class="history-plats" style="margin-top:6px">${badges}</div>
  <div class="cfooter"><span class="cfile">${esc(v.videoFile)}</span></div>
</div>`;
    }).join('');

    // Failures column — from D.activity for this date
    const actGroup=D.activity.find(g=>g.date===date);
    const dateFailed=(actGroup?actGroup.items:[]).filter(i=>i.status==='failed'&&(!activeFilter||i.platform===activeFilter));
    const failedCards=dateFailed.map(i=>`<div class="card" style="border-left:3px solid #f85149">
  <div class="card-top"><span class="badge" style="background:#f8514922;color:#f85149">${platIcon(i.platform)}${esc(i.platform)}</span><span class="ctime">${fmtTime(i.at)}</span></div>
  ${i.title?`<div class="ctitle">${esc(i.title)}</div>`:''}
  <div class="cerr">⚠ ${esc(i.error)}</div>
  <div class="cfooter"><span class="cfile">${esc(i.videoFile)}</span></div>
</div>`).join('');

    if(!uploadCards&&!dlCards&&!failedCards) return'';

    const totalUploaded=filteredVideos.length;
    const totalDownloaded=filteredDls.length;
    return`<div class="day-group">
  <div class="day-hdr"><span class="day-date">${fmtDate(date)}</span><span class="day-cnt">${totalDownloaded} downloaded · ${totalUploaded} uploaded · <span style="color:${dateFailed.length?'#f85149':'#8b949e'}">${dateFailed.length} failed</span></span></div>
  <div class="history-cols">
    <div>
      <div class="history-col-hdr" style="color:#79c0ff99">↓ Downloaded (${totalDownloaded})</div>
      ${dlCards?`<div class="grid">${dlCards}</div>`:'<div style="color:#484f58;font-size:12px;padding:8px 0">No downloads</div>'}
    </div>
    <div>
      <div class="history-col-hdr" style="color:#3fb95099">↑ Uploaded (${totalUploaded})</div>
      ${uploadCards?`<div class="grid">${uploadCards}</div>`:'<div style="color:#484f58;font-size:12px;padding:8px 0">No uploads</div>'}
    </div>
    <div>
      <div class="history-col-hdr" style="color:#f8514999">✗ Failed (${dateFailed.length})</div>
      ${failedCards?`<div class="grid">${failedCards}</div>`:'<div style="color:#484f58;font-size:12px;padding:8px 0">No failures</div>'}
    </div>
  </div>
</div>`;
  }).filter(Boolean).join('');

  document.getElementById('main').innerHTML=chipHtml+(html||'<div class="empty"><h2>No history for selected date</h2></div>');
}

// ── UPLOADS ──────────────────────────────────────────────────────────────────
let activeUploadDateFilter=null;
function renderUploads(){
  // Sidebar: platform filter
  const allItems=D.activity.flatMap(g=>g.items);
  const counts={};
  allItems.forEach(i=>{counts[i.platform]=(counts[i.platform]||0)+1;});
  let s='<div class="stitle">Platform</div>';
  s+=`<div class="fbtn${activeFilter===null?' active':''}" onclick="activeFilter=null;renderUploads()"><span class="fdot" style="background:#8b949e"></span>All<span class="fcnt">${allItems.length}</span></div>`;
  Object.entries(counts).sort((a,b)=>b[1]-a[1]).forEach(([p,c])=>{const cl=pc(p);s+=`<div class="fbtn${activeFilter===p?' active':''}" onclick="activeFilter='${p}';renderUploads()">${platIcon(p)}<span class="fdot" style="background:${cl.dot}"></span>${p}<span class="fcnt">${c}</span></div>`;});
  document.getElementById('sidebar').innerHTML=s;

  const today=new Date().toLocaleDateString('en-CA');
  // Always include today even if empty
  const dateSet=new Set(D.activity.map(g=>g.date));
  dateSet.add(today);
  const allDates=[...dateSet].filter(d=>d!=='unknown').sort().reverse();

  // Count successes/failures across all activity
  let totalOk=0,totalFail=0;
  D.activity.forEach(g=>g.items.forEach(i=>i.status==='success'?totalOk++:totalFail++));

  // Date chips
  const chips=`<div class="date-filter">
    <span class="date-chip${activeUploadDateFilter===null?' active':''}" onclick="activeUploadDateFilter=null;renderUploads()">All dates</span>
    ${allDates.map(d=>`<span class="date-chip${activeUploadDateFilter===d?' active':''}" onclick="activeUploadDateFilter='${d}';renderUploads()">${fmtDate(d)}</span>`).join('')}
  </div>`;

  const dates=activeUploadDateFilter?[activeUploadDateFilter]:allDates;
  const html=dates.map(date=>{
    const group=D.activity.find(g=>g.date===date);
    const allGroupItems=group?group.items:[];
    const items=activeFilter?allGroupItems.filter(i=>i.platform===activeFilter):allGroupItems;
    if(!items.length&&date!==today) return'';
    const ok=items.filter(i=>i.status==='success').length;
    const fail=items.filter(i=>i.status==='failed').length;

    const okCards=items.filter(i=>i.status==='success').map(i=>{
      const c=pc(i.platform);
      return`<div class="card" style="border-color:#3fb95033">
  <div class="card-top">${i.url?`<a href="${esc(i.url)}" target="_blank" class="badge" style="background:${c.bg};color:${c.text};text-decoration:none">${platIcon(i.platform)}${esc(i.platform)} ↗</a>`:`<span class="badge" style="background:${c.bg};color:${c.text}">${platIcon(i.platform)}${esc(i.platform)}</span>`}<span class="ctime">${fmtTime(i.at)}</span></div>
  ${i.title?`<div class="ctitle">${esc(i.title)}</div>`:''}
  <div class="cfooter"><span class="cfile">${esc(i.videoFile)}</span></div>
</div>`;
    }).join('');

    const failCards=items.filter(i=>i.status==='failed').map(i=>`<div class="card" style="border-left:3px solid #f85149">
  <div class="card-top"><span class="badge" style="background:#f8514922;color:#f85149">${platIcon(i.platform)}${esc(i.platform)}</span><span class="ctime">${fmtTime(i.at)}</span></div>
  ${i.title?`<div class="ctitle">${esc(i.title)}</div>`:''}
  <div class="cerr">⚠ ${esc(i.error)}</div>
  <div class="cfooter"><span class="cfile">${esc(i.videoFile)}</span></div>
</div>`).join('');

    return`<div class="day-group">
  <div class="day-hdr">
    <span class="day-date">${fmtDate(date)}</span>
    <span class="day-cnt" style="color:#3fb950">✓ ${ok} uploaded</span>
    <span class="day-cnt" style="color:${fail?'#f85149':'#8b949e'};background:${fail?'#f8514922':'transparent'}">✗ ${fail} failed</span>
  </div>
  ${items.length?`<div style="display:grid;grid-template-columns:1fr 1fr;gap:12px;align-items:start">
    <div>
      <div class="history-col-hdr" style="color:#3fb95099">↑ Uploaded (${ok})</div>
      ${okCards||'<div style="color:#484f58;font-size:12px;padding:8px 0">None</div>'}
    </div>
    <div>
      <div class="history-col-hdr" style="color:#f8514999">✗ Failed (${fail})</div>
      ${failCards||'<div style="color:#484f58;font-size:12px;padding:8px 0">None</div>'}
    </div>
  </div>`:'<div style="color:#484f58;font-size:12px;padding:12px 0">No uploads yet today</div>'}
</div>`;
  }).filter(Boolean).join('');

  document.getElementById('main').innerHTML=chips+(html||'<div class="empty"><h2>No upload activity yet</h2></div>');
}

// ── DOWNLOADS ────────────────────────────────────────────────────────────────
let activeDownloadDateFilter=null;
function renderDownloads(){
  // Source sidebar
  const sources=['all','bluesky','dailymotion','reddit','twitch'];
  let s='<div class="stitle">Source</div>';
  sources.forEach(src=>{
    const cnt=src==='all'?D.downloads.length:D.downloads.filter(d=>d.source===src).length;
    const dot=src==='bluesky'?'#0085ff':src==='reddit'?'#ff4500':src==='twitch'?'#9146ff':src==='dailymotion'?'#4a80d4':'#8b949e';
    s+=`<div class="fbtn${activeFilter===(src==='all'?null:src)?' active':''}" onclick="activeFilter=${src==='all'?'null':`'${src}'`};renderDownloads()"><span class="fdot" style="background:${dot}"></span>${src.charAt(0).toUpperCase()+src.slice(1)}<span class="fcnt">${cnt}</span></div>`;
  });
  document.getElementById('sidebar').innerHTML=s;

  const filtered=D.downloads.filter(d=>!activeFilter||d.source===activeFilter);
  if(!filtered.length){document.getElementById('main').innerHTML='<div class="empty"><h2>No downloads yet</h2><p>Run the pipeline to download videos.</p></div>';return;}

  // Group by date client-side
  const today=new Date().toLocaleDateString('en-CA');
  const byDate={};
  const addDate=d=>{if(!byDate[d])byDate[d]=[];};
  addDate(today); // always show today
  filtered.forEach(d=>{
    let date='unknown';
    try{date=d.downloadedAt?new Date(d.downloadedAt).toLocaleDateString('en-CA'):'unknown';}catch{}
    addDate(date);
    byDate[date].push(d);
  });
  const allDates=Object.keys(byDate).filter(d=>d!=='unknown').sort().reverse();
  if(byDate['unknown']&&byDate['unknown'].length) allDates.push('unknown');

  // Date chips
  const chips=`<div class="date-filter">
    <span class="date-chip${activeDownloadDateFilter===null?' active':''}" onclick="activeDownloadDateFilter=null;renderDownloads()">All dates</span>
    ${allDates.filter(d=>d!=='unknown').map(d=>`<span class="date-chip${activeDownloadDateFilter===d?' active':''}" onclick="activeDownloadDateFilter='${d}';renderDownloads()">${fmtDate(d)}</span>`).join('')}
  </div>`;

  const dates=activeDownloadDateFilter?[activeDownloadDateFilter]:allDates;
  const html=dates.map(date=>{
    const list=byDate[date]||[];
    if(!list.length&&date!==today) return'';
    const failed=list.filter(d=>!d.videoFile||d.videoFile==='null').length;

    const cards=list.map(d=>{
      const ok=d.videoFile&&d.videoFile!=='null';
      const srcDot=d.source==='bluesky'?'#0085ff':d.source==='reddit'?'#ff4500':d.source==='twitch'?'#9146ff':'#4a80d4';
      const srcText=d.source==='bluesky'?'#79c0ff':d.source==='reddit'?'#ff6314':d.source==='twitch'?'#bf94ff':'#7eb2ff';
      const srcBadge=d.sourceUrl
        ?`<a href="${esc(d.sourceUrl)}" target="_blank" class="badge" style="background:${srcDot}22;color:${srcText};text-decoration:none">${d.source} ↗</a>`
        :`<span class="badge" style="background:${srcDot}22;color:${srcText}">${d.source}</span>`;
      const platBadges=(d.uploadedTo||[]).map(pu=>{
        const p=pu.platform||pu; const c=pc(p);
        return pu.url
          ?`<a href="${esc(pu.url)}" target="_blank" class="uplat" style="background:${c.bg};color:${c.text};text-decoration:none">${platIcon(p)}${esc(p)} ↗</a>`
          :`<span class="uplat" style="background:${c.bg};color:${c.text}">${platIcon(p)}${esc(p)}</span>`;
      }).join('');
      const border=ok?'':(ok===false?'border-left:3px solid #f85149':'');
      return`<div class="card" style="${border}">
  <div class="card-top">${srcBadge}<span class="ctime">${fmtTime(d.downloadedAt)}</span></div>
  ${d.title?`<div class="ctitle">${esc(d.title)}</div>`:'<div class="ctitle" style="color:#484f58">No title</div>'}
  ${d.description?`<div class="cdesc">${esc(d.description.substring(0,130))}${d.description.length>130?'…':''}</div>`:''}
  ${d.author?`<div style="font-size:11px;color:#8b949e;margin-bottom:5px">👤 ${esc(d.author)}</div>`:''}
  <div class="ceng">${d.likes?`❤️ ${d.likes.toLocaleString()}`:''}${d.reposts?` 🔁 ${d.reposts.toLocaleString()}`:''}${d.views?` 👁 ${d.views.toLocaleString()}`:''}</div>
  ${!ok?`<div class="cerr" style="margin-top:6px">⚠ Download failed — file not saved</div>`:''}
  <div class="cfooter">
    <span class="cfile">${esc(d.videoFile||'—')}</span>
    ${d.uploaded?`<span style="font-size:10px;color:#3fb950;flex-shrink:0">✓ uploaded</span>`:'<span style="font-size:10px;color:#8b949e;flex-shrink:0">pending</span>'}
  </div>
  ${platBadges?`<div class="uploaded-plats">${platBadges}</div>`:''}
</div>`;
    }).join('');

    return`<div class="day-group">
  <div class="day-hdr">
    <span class="day-date">${fmtDate(date)}</span>
    <span class="day-cnt">${list.length} video${list.length!==1?'s':''}</span>
    ${failed>0?`<span class="day-cnt" style="color:#f85149;background:#f8514922">✗ ${failed} failed</span>`:''}
  </div>
  ${list.length?`<div class="grid">${cards}</div>`:'<div style="color:#484f58;font-size:12px;padding:12px 0">No downloads yet today</div>'}
</div>`;
  }).filter(Boolean).join('');

  document.getElementById('main').innerHTML=chips+(html||'<div class="empty"><h2>Nothing for selected date</h2></div>');
}

// ── FAILURES ─────────────────────────────────────────────────────────────────
let activeFailureDateFilter=null;
function renderFailures(){
  // Sidebar: platform filter
  const counts={};
  D.failures.forEach(f=>{counts[f.platform]=(counts[f.platform]||0)+1;});
  let s='<div class="stitle">Platform</div>';
  s+=`<div class="fbtn${activeFilter===null?' active':''}" onclick="activeFilter=null;renderFailures()"><span class="fdot" style="background:#8b949e"></span>All<span class="fcnt">${D.failures.length}</span></div>`;
  Object.entries(counts).sort((a,b)=>b[1]-a[1]).forEach(([p,c])=>{const cl=pc(p);s+=`<div class="fbtn${activeFilter===p?' active':''}" onclick="activeFilter='${p}';renderFailures()">${platIcon(p)}<span class="fdot" style="background:${cl.dot}"></span>${p}<span class="fcnt">${c}</span></div>`;});
  document.getElementById('sidebar').innerHTML=s;

  const filtered=D.failures.filter(f=>!activeFilter||f.platform===activeFilter);
  if(!filtered.length){document.getElementById('main').innerHTML='<div class="empty"><h2>No failures</h2><p>All uploads succeeded.</p></div>';return;}

  // Group by date
  const byDate={};
  const addDate=d=>{if(!byDate[d])byDate[d]=[];};
  filtered.forEach(f=>{
    let date='unknown';
    try{date=f.failedAt?new Date(f.failedAt).toLocaleDateString('en-CA'):'unknown';}catch{}
    addDate(date);
    byDate[date].push(f);
  });
  const allDates=Object.keys(byDate).filter(d=>d!=='unknown').sort().reverse();
  if(byDate['unknown']&&byDate['unknown'].length) allDates.push('unknown');

  const chips=`<div class="date-filter">
    <span class="date-chip${activeFailureDateFilter===null?' active':''}" onclick="activeFailureDateFilter=null;renderFailures()">All dates</span>
    ${allDates.filter(d=>d!=='unknown').map(d=>`<span class="date-chip${activeFailureDateFilter===d?' active':''}" onclick="activeFailureDateFilter='${d}';renderFailures()">${fmtDate(d)}</span>`).join('')}
  </div>`;

  const dates=activeFailureDateFilter?[activeFailureDateFilter]:allDates;
  const html=dates.map(date=>{
    const list=byDate[date]||[];
    if(!list.length) return'';
    const cards=list.map(f=>{
      return`<div class="card" style="border-left:3px solid #f85149">
  <div class="card-top">
    <span class="badge" style="background:#f8514922;color:#f85149">${platIcon(f.platform)}${esc(f.platform)}</span>
    <span class="ctime">${fmtDateTime(f.failedAt)}</span>
  </div>
  ${f.title?`<div class="ctitle">${esc(f.title)}</div>`:''}
  <div class="cerr">⚠ ${esc(f.error)}</div>
  <div class="cfooter"><span class="cfile">${esc(f.videoFile)}</span></div>
</div>`;
    }).join('');
    return`<div class="day-group">
  <div class="day-hdr">
    <span class="day-date">${fmtDate(date)}</span>
    <span class="day-cnt" style="color:#f85149;background:#f8514922">✗ ${list.length} failed</span>
  </div>
  <div class="grid">${cards}</div>
</div>`;
  }).filter(Boolean).join('');

  document.getElementById('main').innerHTML=chips+(html||'<div class="empty"><h2>No failures for selected date</h2></div>');
}

// ── LOG ───────────────────────────────────────────────────────────────────────
let logFilter='';
function renderLog(){
  document.getElementById('sidebar').innerHTML='';
  document.getElementById('main').innerHTML=`
<div class="log-hdr">
  <input class="log-search" id="logSearch" placeholder="Filter logs..." oninput="logFilter=this.value;renderLogContent()" value="${esc(logFilter)}">
  <button class="btn-sm" onclick="document.getElementById('logBox').scrollTop=999999">↓ Bottom</button>
  <button class="btn-sm" onclick="document.getElementById('logBox').scrollTop=0">↑ Top</button>
</div>
<div class="log-wrap" id="logBox"><span style="color:#484f58">Loading...</span></div>`;
  fetch('/api/log').then(r=>r.json()).then(text=>{
    window._logText=text;
    renderLogContent();
    const box=document.getElementById('logBox');
    if(!logFilter) box.scrollTop=box.scrollHeight;
  });
}

function renderLogContent(){
  const box=document.getElementById('logBox');
  if(!box||!window._logText) return;
  const filter=logFilter.toLowerCase();
  const lines=window._logText.split('\\n');
  const html=lines.filter(l=>!filter||l.toLowerCase().includes(filter)).map(line=>{
    const e=esc(line);
    if(line.includes('[OK]')||line.includes('✅')||line.includes('complete')||line.includes('Uploaded to')||line.includes('OK')) return`<span class="ok">${e}</span>`;
    if(line.includes('[FAIL]')||line.includes('⚠')||line.includes('FATAL')||line.includes('Exception')||line.includes('Error')||line.includes('FAILED')) return`<span class="fail-line">${e}</span>`;
    if(line.includes('━━━')||line.includes('===')||line.includes('🚀')||line.includes('📥')||line.includes('📤')) return`<span class="sep">${e}</span>`;
    if(line.includes('Sleeping')||line.includes('Waiting')||line.includes('Processing')||line.includes('⏳')||line.includes('⏰')||line.includes('🚫')) return`<span class="warn">${e}</span>`;
    if(line.includes('Scanning')||line.includes('Fetching')||line.includes('Found')) return`<span class="dim">${e}</span>`;
    return e;
  }).join('\\n');
  box.innerHTML=html;
}

initPlatformSelect();
refreshAll();
updateCronStatus();
setInterval(refreshAll,30000);
setInterval(updateCronStatus,10000);
setInterval(()=>{
  updateStats();
  updateProgress();
  updateRunStatus();
  if(activeTab==='log')renderLog();
},5000);
</script>
</body>
</html>
""";
    }
}
