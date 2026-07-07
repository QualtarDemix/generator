package com.generator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.generator.config.AppConfig;
import com.generator.config.WorkerConfig;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.google.api.client.auth.oauth2.Credential;
import com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeFlow;
import com.google.api.client.googleapis.auth.oauth2.GoogleClientSecrets;
import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.util.store.FileDataStoreFactory;
import com.google.api.services.youtube.YouTube;
import okhttp3.OkHttpClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Multi-worker dashboard.
 * Hosts AccountWorker instances in-process (no child processes).
 * WorkerScheduler drives periodic runs; HTTP endpoints expose controls.
 */
public class DashboardMain {

    private static final int PORT = 9090;

    // ── In-memory worker registry (owned by this process) ─────────────────
    private static List<AccountWorker> workers;
    private static WorkerScheduler     scheduler;
    private static SharedPool          pool;
    private static ObjectMapper        mapper;
    private static WorkerConfig[]      workerConfigs;

    // ── Analytics background cache ────────────────────────────────────────
    private static volatile String  perfCache   = null;   // null = never fetched
    private static volatile boolean perfLoading = false;
    // YouTube analytics — cached separately for 24h to avoid burning API quota on every refresh
    private static volatile String  ytCache          = null;
    private static volatile java.time.Instant ytCacheFetchedAt = java.time.Instant.EPOCH;
    private static final java.util.concurrent.ExecutorService perfExec =
        java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "perf-fetch");
            t.setDaemon(true);
            return t;
        });
    private static final java.util.List<String> anaLog =
        new java.util.concurrent.CopyOnWriteArrayList<>();

    // ── Startup ───────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        mapper = new ObjectMapper();

        WorkerConfig[] configs = mapper.readValue(
                new java.io.File(AppConfig.WORKERS_CONFIG), WorkerConfig[].class);
        workerConfigs = configs;

        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(30))
                .readTimeout(Duration.ofMinutes(5))
                .writeTimeout(Duration.ofMinutes(5))
                .build();

        pool    = new SharedPool(mapper);
        pool.reload();
        workers = new ArrayList<>();
        for (WorkerConfig cfg : configs) {
            if (cfg.isEnabled()) workers.add(new AccountWorker(cfg, pool, mapper, client));
            else System.out.println("[Dashboard] Skipping disabled worker: " + cfg.id());
        }

        scheduler = new WorkerScheduler(workers, mapper);
        scheduler.start();

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/",                  ex -> serve(ex, "text/html; charset=utf-8",
                dashboardHtml().getBytes(StandardCharsets.UTF_8)));
        server.createContext("/api/workers",       ex -> serveJson(ex, workersJson()));
        server.createContext("/api/stats",         ex -> serveJson(ex, statsJson()));
        server.createContext("/api/uploads",       ex -> serveJson(ex, uploadsJson()));
        server.createContext("/api/history",       ex -> serveJson(ex, historyJson()));
        server.createContext("/api/downloads",     ex -> serveJson(ex, downloadsJson()));
        server.createContext("/thumb/",            ex -> serveThumbnail(ex));
        server.createContext("/api/failures",      ex -> serveJson(ex, failuresJson()));
        server.createContext("/api/platform-stats",ex -> serveJson(ex, platformStatsJson()));
        server.createContext("/api/performance",         ex -> serveJson(ex, performanceJson(false)));
        server.createContext("/api/performance/refresh", ex -> serveJson(ex, performanceJson(true)));
        server.createContext("/api/ana/log",             ex -> {
            try {
                ObjectNode n = mapper.createObjectNode();
                ArrayNode lines = mapper.createArrayNode();
                anaLog.forEach(lines::add);
                n.set("lines", lines);
                n.put("loading", perfLoading);
                serveJson(ex, mapper.writeValueAsString(n));
            } catch (Exception e) { serveJson(ex, "{}"); }
        });
        server.createContext("/api/log",           ex -> serveJson(ex, logLines(ex)));

        // Per-worker controls: /api/worker/{id}/run|force|stop
        server.createContext("/api/worker/", ex -> {
            String[] parts = ex.getRequestURI().getPath().split("/");
            if (parts.length >= 5) {
                String wid = parts[3], action = parts[4];
                if ("run".equals(action))     scheduler.triggerNow(wid);
                if ("force".equals(action))   scheduler.forceNow(wid);
                if ("stop".equals(action))    scheduler.stopWorker(wid);
                if ("disable".equals(action)) workers.stream().filter(w -> w.workerId().equals(wid)).findFirst().ifPresent(AccountWorker::disable);
                if ("enable".equals(action))  workers.stream().filter(w -> w.workerId().equals(wid)).findFirst().ifPresent(AccountWorker::enable);
                if ("recent".equals(action))  { serveJson(ex, recentEventsJson(wid)); return; }
            }
            serveJson(ex, workersJson());
        });

        // Global controls
        server.createContext("/api/run/all",         ex -> { scheduler.triggerAll();    serveJson(ex, workersJson()); });
        server.createContext("/api/run/stop",        ex -> { workers.forEach(AccountWorker::requestStop); serveJson(ex, workersJson()); });
        server.createContext("/api/scheduler/pause", ex -> { scheduler.pause();  serveJson(ex, schedulerJson()); });
        server.createContext("/api/scheduler/resume",ex -> { scheduler.resume(); serveJson(ex, schedulerJson()); });
        server.createContext("/api/scheduler/status",ex -> serveJson(ex, schedulerJson()));

        server.start();
        System.out.println("Dashboard → http://localhost:" + PORT);
        try { new ProcessBuilder("open", "http://localhost:" + PORT).start(); } catch (Exception ignored) {}
        performanceJson(false);
    }

    // ── HTTP helpers ──────────────────────────────────────────────────────

    private static void serve(HttpExchange ex, String ct, byte[] body) throws java.io.IOException {
        ex.getResponseHeaders().set("Content-Type", ct);
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(200, body.length);
        try (var out = ex.getResponseBody()) { out.write(body); }
    }
    private static void serveJson(HttpExchange ex, String json) throws java.io.IOException {
        serve(ex, "application/json", json.getBytes(StandardCharsets.UTF_8));
    }
    private static void serveThumbnail(HttpExchange ex) throws java.io.IOException {
        // /thumb/{source}/{filename}
        String[] parts = ex.getRequestURI().getPath().split("/", 4);
        if (parts.length < 4) { ex.sendResponseHeaders(404, -1); return; }
        String source   = parts[2];
        String filename = parts[3];
        Path thumbPath  = Path.of(AppConfig.VIRAL_REELS_DIR, source, filename);
        if (!Files.exists(thumbPath)) { ex.sendResponseHeaders(404, -1); return; }
        byte[] data = Files.readAllBytes(thumbPath);
        ex.getResponseHeaders().set("Content-Type", "image/jpeg");
        ex.getResponseHeaders().set("Cache-Control", "max-age=86400");
        ex.sendResponseHeaders(200, data.length);
        try (var out = ex.getResponseBody()) { out.write(data); }
    }

    // ── /api/scheduler/status ────────────────────────────────────────────

    private static String schedulerJson() {
        try {
            ObjectNode n = mapper.createObjectNode();
            n.put("paused", scheduler.isPaused());
            ArrayNode nextRuns = mapper.createArrayNode();
            for (AccountWorker w : workers) {
                ObjectNode r = mapper.createObjectNode();
                r.put("id",        w.workerId());
                r.put("nextRunAt", scheduler.getNextRunAt(w.workerId()));
                nextRuns.add(r);
            }
            n.set("nextRuns", nextRuns);
            return mapper.writeValueAsString(n);
        } catch (Exception e) { return "{}"; }
    }

    // ── /api/workers — real-time worker states ────────────────────────────

    private static String workersJson() {
        try {
            ArrayNode arr = mapper.createArrayNode();
            String today  = LocalDate.now().toString();
            for (AccountWorker w : workers) {
                ObjectNode n = mapper.createObjectNode();
                n.put("id",        w.workerId());
                n.put("name",      w.workerName());
                n.put("status",    w.getStatus().name());
                n.put("disabled",  w.isDisabled());
                n.put("uploads",   w.uploadCount());
                n.put("lastError", w.lastError());
                // Fall back to persisted state if no run has happened this session
                String lastRun = w.lastRunAt();
                if (lastRun == null || lastRun.isEmpty()) {
                    try {
                        Path sf = Path.of("./media/.run_state_" + w.workerId());
                        if (Files.exists(sf)) {
                            JsonNode st = mapper.readTree(sf.toFile());
                            String iso = st.path("lastRunAt").asText("");
                            if (!iso.isEmpty())
                                lastRun = Instant.parse(iso)
                                    .atZone(ZoneId.systemDefault())
                                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                        }
                    } catch (Exception ignored) {}
                }
                n.put("lastRunAt", lastRun != null ? lastRun : "");

                // Per-platform budget from this worker's own log
                ObjectNode budget = mapper.createObjectNode();
                Path logPath = Path.of("./media/upload_log_" + w.workerId() + ".json");
                if (Files.exists(logPath)) {
                    JsonNode log = mapper.readTree(logPath.toFile());

                    // Collect ordered attempts per platform for today
                    Map<String, List<String[]>> attemptsByPlat = new HashMap<>();
                    for (JsonNode fileUploads : log.path("uploads")) {
                        for (JsonNode item : fileUploads) {
                            String plat = item.path("platform").asText("");
                            String at   = item.path("uploadedAt").asText("");
                            try {
                                String d = Instant.parse(at).atZone(ZoneId.systemDefault()).toLocalDate().toString();
                                if (today.equals(d) && !plat.isEmpty())
                                    attemptsByPlat.computeIfAbsent(plat, k -> new ArrayList<>()).add(new String[]{at, "ok"});
                            } catch (Exception ignored) {}
                        }
                    }
                    for (JsonNode failList : log.path("failures")) {
                        for (JsonNode item : failList) {
                            String plat = item.path("platform").asText("");
                            String at   = item.path("failedAt").asText("");
                            try {
                                String d = Instant.parse(at).atZone(ZoneId.systemDefault()).toLocalDate().toString();
                                if (today.equals(d) && !plat.isEmpty())
                                    attemptsByPlat.computeIfAbsent(plat, k -> new ArrayList<>()).add(new String[]{at, "fail"});
                            } catch (Exception ignored) {}
                        }
                    }

                    AppConfig.PLATFORM_LIMITS.keySet().forEach(plat -> {
                        int used = log.path("daily").path(today).path(plat).asInt(0);
                        int max  = AppConfig.PLATFORM_LIMITS.get(plat).dailyMax();
                        List<String[]> attempts = new ArrayList<>(attemptsByPlat.getOrDefault(plat, List.of()));
                        attempts.sort(Comparator.comparing(a -> a[0]));
                        ObjectNode pb = mapper.createObjectNode();
                        pb.put("used", used);
                        pb.put("max",  max);
                        ArrayNode attNode = mapper.createArrayNode();
                        attempts.forEach(a -> attNode.add(a[1]));
                        pb.set("attempts", attNode);
                        budget.set(plat, pb);
                    });
                }
                n.set("budget", budget);
                n.put("nextRunAt", scheduler.getNextRunAt(w.workerId()));

                // Today's upload count from log (survives dashboard restarts)
                int uploadsToday = 0;
                Path logPath2 = Path.of("./media/upload_log_" + w.workerId() + ".json");
                if (Files.exists(logPath2)) {
                    try {
                        JsonNode log2 = mapper.readTree(logPath2.toFile());
                        for (JsonNode cnt : log2.path("daily").path(today)) uploadsToday += cnt.asInt(0);
                    } catch (Exception ignored) {}
                }
                // Also count from legacy log for worker1
                if ("worker1".equals(w.workerId())) {
                    Path legacyLog = Path.of("./media/upload_log.json");
                    if (Files.exists(legacyLog)) {
                        try {
                            JsonNode log2 = mapper.readTree(legacyLog.toFile());
                            for (JsonNode cnt : log2.path("daily").path(today)) uploadsToday += cnt.asInt(0);
                        } catch (Exception ignored) {}
                    }
                }
                n.put("uploadsToday", uploadsToday);
                arr.add(n);
            }
            return mapper.writeValueAsString(arr);
        } catch (Exception e) { return "[]"; }
    }

    // ── /api/stats — aggregate across all worker logs ─────────────────────

    private static String statsJson() {
        try {
            ObjectNode result = mapper.createObjectNode();
            String today   = LocalDate.now().toString();
            String weekAgo = LocalDate.now().minusDays(7).toString();

            int totalToday = 0, totalWeek = 0, totalAll = 0, failCount = 0;
            ObjectNode todayCounts     = mapper.createObjectNode();
            ObjectNode todayFailCounts = mapper.createObjectNode();
            ObjectNode limits          = mapper.createObjectNode();
            AppConfig.PLATFORM_LIMITS.forEach((k, v) -> limits.put(k, v.dailyMax()));

            // Aggregate across all worker logs
            List<Path> logs = new ArrayList<>();
            logs.add(Path.of("./media/upload_log.json")); // legacy worker1 log
            for (AccountWorker w : workers)
                logs.add(Path.of("./media/upload_log_" + w.workerId() + ".json"));

            Set<String> seenLogs = new HashSet<>();
            for (Path logPath : logs) {
                String key = logPath.toString();
                if (!seenLogs.add(key) || !Files.exists(logPath)) continue;
                JsonNode log = mapper.readTree(logPath.toFile());

                log.path("daily").path(today).fields().forEachRemaining(e ->
                    todayCounts.put(e.getKey(), todayCounts.path(e.getKey()).asInt(0) + e.getValue().asInt(0)));

                for (JsonNode uploads : log.path("uploads")) {
                    for (JsonNode item : uploads) {
                        totalAll++;
                        String at = item.isObject() ? item.path("uploadedAt").asText("") : "";
                        if (!at.isEmpty()) {
                            String d = Instant.parse(at).atZone(ZoneId.systemDefault()).toLocalDate().toString();
                            if (today.equals(d))                      totalToday++;
                            if (d.compareTo(weekAgo) >= 0)            totalWeek++;
                        }
                    }
                }

                for (JsonNode fa : log.path("failures")) failCount += fa.size();
                log.path("failures").fields().forEachRemaining(fEntry -> {
                    for (JsonNode item : fEntry.getValue()) {
                        String plat = item.path("platform").asText("");
                        String at   = item.path("failedAt").asText("");
                        try {
                            String d = Instant.parse(at).atZone(ZoneId.systemDefault()).toLocalDate().toString();
                            if (today.equals(d) && !plat.isEmpty())
                                todayFailCounts.put(plat, todayFailCounts.path(plat).asInt(0) + 1);
                        } catch (Exception ignored) {}
                    }
                });
            }

            // Count downloaded videos on disk across all sources
            int dlCount = 0;
            for (String source : List.of("tiktok", "dailymotion", "instagram", "bluesky", "reddit")) {
                Path metaFile = Path.of(AppConfig.VIRAL_REELS_DIR, source, "metadata.json");
                if (!Files.exists(metaFile)) continue;
                JsonNode videos = mapper.readTree(metaFile.toFile());
                if (videos.isArray()) {
                    for (JsonNode v : videos) {
                        String file = v.path("downloadedFile").asText("");
                        if (!file.isEmpty() && Files.exists(Path.of(AppConfig.VIRAL_REELS_DIR, source, file)))
                            dlCount++;
                    }
                }
            }

            result.set("limits",          limits);
            result.set("todayCounts",     todayCounts);
            result.set("todayFailCounts", todayFailCounts);
            result.put("totalToday",      totalToday);
            result.put("totalWeek",       totalWeek);
            result.put("totalAll",        totalAll);
            result.put("failures",        failCount);
            result.put("totalDownloads",  dlCount);
            result.put("workerCount",     workers.size());
            result.put("activeWorkers",   (int) workers.stream().filter(AccountWorker::isRunning).count());
            return mapper.writeValueAsString(result);
        } catch (Exception e) { return "{}"; }
    }

    // ── /api/uploads ──────────────────────────────────────────────────────

    private static String uploadsJson() {
        try {
            // Source thumbnail lookup + origin source from metadata
            Map<String, String> thumbMap    = new HashMap<>();
            Map<String, String> videoUrlMap = new HashMap<>();
            Map<String, String> sourceMap   = new HashMap<>(); // filename → bluesky/reddit/etc.
            for (String source : List.of("tiktok", "dailymotion", "instagram", "bluesky", "reddit")) {
                Path metaFile = Path.of(AppConfig.VIRAL_REELS_DIR, source, "metadata.json");
                if (!Files.exists(metaFile)) continue;
                try {
                    JsonNode videos = mapper.readTree(metaFile.toFile());
                    if (!videos.isArray()) continue;
                    for (JsonNode v : videos) {
                        String file = v.path("downloadedFile").asText("");
                        if (!file.isEmpty()) {
                            String rawThumb2 = v.path("thumbnailUrl").asText("");
                            String thumbUrl2 = (!rawThumb2.isEmpty() && !rawThumb2.startsWith("http"))
                                    ? "/thumb/" + source + "/" + rawThumb2 : rawThumb2;
                            thumbMap.put(file,    thumbUrl2);
                            videoUrlMap.put(file, v.path("videoUrl").asText(""));
                            sourceMap.put(file,   source);
                        }
                    }
                } catch (Exception ignored) {}
            }

            // Build workerId → config lookup for worker name + niche
            Map<String, WorkerConfig> wcMap = new HashMap<>();
            if (workerConfigs != null) for (WorkerConfig wc : workerConfigs) wcMap.put(wc.id(), wc);

            Map<String, List<ObjectNode>> byDate = new TreeMap<>(Comparator.reverseOrder());
            List<Path> logs = allLogs();
            Set<String> seenLogs = new HashSet<>();
            for (Path p : logs) {
                if (!seenLogs.add(p.toString()) || !Files.exists(p)) continue;
                // Extract workerId from filename: upload_log_worker1.json → worker1
                String fname = p.getFileName().toString();
                String logWid = fname.replace("upload_log_", "").replace(".json", "");
                if (logWid.equals("upload_log") || logWid.isEmpty()) logWid = "worker1";
                WorkerConfig logWc = wcMap.get(logWid);
                String logWorkerName = logWc != null ? logWc.name() : logWid;
                String logNiche      = logWc != null && logWc.niche() != null ? logWc.niche() : "";
                final String fwid = logWid, fwname = logWorkerName, fniche = logNiche;
                JsonNode log = mapper.readTree(p.toFile());
                log.path("uploads").fields().forEachRemaining(e -> {
                    String file = e.getKey();
                    for (JsonNode item : e.getValue()) {
                        ObjectNode u = mapper.createObjectNode();
                        u.put("videoFile", file);
                        String at = item.isObject() ? item.path("uploadedAt").asText("") : "";
                        u.put("platform",     item.isObject() ? item.path("platform").asText()  : "");
                        u.put("uploadedAt",   at);
                        u.put("url",          item.isObject() ? item.path("url").asText("")      : "");
                        u.put("title",        item.isObject() ? item.path("title").asText("")    : "");
                        u.put("hashtags",     item.isObject() ? item.path("hashtags").asText("") : "");
                        u.put("thumbnailUrl", thumbMap.getOrDefault(file, ""));
                        u.put("videoUrl",     videoUrlMap.getOrDefault(file, ""));
                        u.put("source",       sourceMap.getOrDefault(file, ""));
                        u.put("workerId",     fwid);
                        u.put("workerName",   fwname);
                        u.put("niche",        fniche);
                        String d = "unknown";
                        try { d = Instant.parse(at).atZone(ZoneId.systemDefault()).toLocalDate().toString(); } catch (Exception ignored) {}
                        byDate.computeIfAbsent(d, k -> new ArrayList<>()).add(u);
                    }
                });
            }
            ArrayNode result = mapper.createArrayNode();
            byDate.forEach((date, list) -> {
                list.sort((a, b) -> b.path("uploadedAt").asText("").compareTo(a.path("uploadedAt").asText("")));
                ObjectNode g = mapper.createObjectNode(); g.put("date", date);
                ArrayNode arr = mapper.createArrayNode(); list.forEach(arr::add); g.set("uploads", arr);
                result.add(g);
            });
            return mapper.writeValueAsString(result);
        } catch (Exception e) { return "[]"; }
    }

    // ── /api/history ──────────────────────────────────────────────────────

    private static String historyJson() {
        try {
            // Build filename → thumbnailUrl/videoUrl/source lookup from metadata
            Map<String, String> thumbMap    = new HashMap<>();
            Map<String, String> videoUrlMap = new HashMap<>();
            Map<String, String> sourceMap   = new HashMap<>();
            for (String source : List.of("tiktok", "dailymotion", "instagram", "bluesky", "reddit")) {
                Path metaFile = Path.of(AppConfig.VIRAL_REELS_DIR, source, "metadata.json");
                if (!Files.exists(metaFile)) continue;
                JsonNode videos = mapper.readTree(metaFile.toFile());
                if (!videos.isArray()) continue;
                for (JsonNode v : videos) {
                    String file = v.path("downloadedFile").asText("");
                    if (!file.isEmpty()) {
                        String rawThumb = v.path("thumbnailUrl").asText("");
                        String thumbUrl = (!rawThumb.isEmpty() && !rawThumb.startsWith("http"))
                                ? "/thumb/" + source + "/" + rawThumb : rawThumb;
                        thumbMap.put(file,    thumbUrl);
                        videoUrlMap.put(file, v.path("videoUrl").asText(""));
                        sourceMap.put(file,   source);
                    }
                }
            }

            Map<String, List<ObjectNode>> byFile = new LinkedHashMap<>();
            Set<String> seenLogs = new HashSet<>();
            for (Path p : allLogs()) {
                if (!seenLogs.add(p.toString()) || !Files.exists(p)) continue;
                JsonNode log = mapper.readTree(p.toFile());
                log.path("uploads").fields().forEachRemaining(e -> {
                    List<ObjectNode> list = byFile.computeIfAbsent(e.getKey(), k -> new ArrayList<>());
                    for (JsonNode item : e.getValue()) {
                        if (!item.isObject()) continue;
                        ObjectNode u = mapper.createObjectNode();
                        u.put("platform",    item.path("platform").asText());
                        u.put("uploadedAt",  item.path("uploadedAt").asText(""));
                        u.put("url",         item.path("url").asText(""));
                        u.put("title",       item.path("title").asText(""));
                        u.put("description", item.path("description").asText(""));
                        u.put("hashtags",    item.path("hashtags").asText(""));
                        list.add(u);
                    }
                });
            }
            ArrayNode result = mapper.createArrayNode();
            byFile.entrySet().stream()
                .sorted((a, b) -> {
                    String la = a.getValue().stream().map(n -> n.path("uploadedAt").asText("")).max(String::compareTo).orElse("");
                    String lb = b.getValue().stream().map(n -> n.path("uploadedAt").asText("")).max(String::compareTo).orElse("");
                    return lb.compareTo(la);
                }).forEach(e -> {
                    String vf = e.getKey();
                    ObjectNode row = mapper.createObjectNode();
                    row.put("videoFile",    vf);
                    row.put("uploadCount",  e.getValue().size());
                    row.put("thumbnailUrl", thumbMap.getOrDefault(vf, ""));
                    row.put("videoUrl",     videoUrlMap.getOrDefault(vf, ""));
                    row.put("source",       sourceMap.getOrDefault(vf, ""));
                    row.put("title", e.getValue().stream().map(n -> n.path("title").asText(""))
                            .filter(t -> !t.isEmpty()).findFirst().orElse(""));
                    row.put("hashtags", e.getValue().stream().map(n -> n.path("hashtags").asText(""))
                            .filter(h -> !h.isEmpty()).findFirst().orElse(""));
                    ArrayNode uploads = mapper.createArrayNode();
                    e.getValue().stream()
                        .sorted((a, b) -> b.path("uploadedAt").asText("").compareTo(a.path("uploadedAt").asText("")))
                        .forEach(uploads::add);
                    row.set("uploads", uploads);
                    result.add(row);
                });
            return mapper.writeValueAsString(result);
        } catch (Exception e) { return "[]"; }
    }

    // ── /api/downloads ────────────────────────────────────────────────────

    private static String downloadsJson() {
        try {
            ObjectMapper m = mapper;
            ArrayNode result = m.createArrayNode();
            Map<String, List<ObjectNode>> uploadedPlatforms = new HashMap<>();
            for (Path logPath : allLogs()) {
                if (!Files.exists(logPath)) continue;
                JsonNode log = m.readTree(logPath.toFile());
                log.path("uploads").fields().forEachRemaining(e -> {
                    List<ObjectNode> list = uploadedPlatforms.computeIfAbsent(e.getKey(), k -> new ArrayList<>());
                    for (JsonNode item : e.getValue()) {
                        if (!item.isObject()) continue;
                        ObjectNode u = m.createObjectNode();
                        u.put("platform", item.path("platform").asText(""));
                        u.put("url",      item.path("url").asText(""));
                        list.add(u);
                    }
                });
            }
            for (String source : List.of("tiktok", "dailymotion", "instagram", "bluesky", "reddit")) {
                Path metaFile = Path.of(AppConfig.VIRAL_REELS_DIR, source, "metadata.json");
                if (!Files.exists(metaFile)) continue;
                JsonNode videos = m.readTree(metaFile.toFile());
                if (!videos.isArray()) continue;
                for (JsonNode v : videos) {
                    String file = v.path("downloadedFile").asText("");
                    if (file.isEmpty()) continue;
                    boolean onDisk = Files.exists(Path.of(AppConfig.VIRAL_REELS_DIR, source, file));
                    ObjectNode row = m.createObjectNode();
                    row.put("source",       source);
                    row.put("file",         file);
                    row.put("onDisk",       onDisk);
                    row.put("title",        v.path("title").asText(""));
                    row.put("duration",     v.path("durationSeconds").asInt(0));
                    row.put("downloadedAt", v.path("downloadedAt").asText(""));
                    row.put("discoveredVia",v.path("discoveredVia").asText(""));
                    row.put("fileSize",     onDisk ? new java.io.File(AppConfig.VIRAL_REELS_DIR + "/" + source + "/" + file).length() : 0L);
                    String rawThumb = v.path("thumbnailUrl").asText("");
                    String thumbUrl = "";
                    if (!rawThumb.isEmpty()) {
                        if (!rawThumb.startsWith("http")) {
                            // local file — only serve if it actually exists on disk
                            Path tp = Path.of(AppConfig.VIRAL_REELS_DIR, source, rawThumb);
                            if (Files.exists(tp)) thumbUrl = "/thumb/" + source + "/" + rawThumb;
                        } else {
                            thumbUrl = rawThumb; // CDN URL — pass through
                        }
                    }
                    row.put("thumbnailUrl", thumbUrl);
                    row.put("videoUrl",     v.path("videoUrl").asText(""));
                    row.put("author",       v.path("author").path("handle").asText(""));
                    row.put("displayName",  v.path("author").path("displayName").asText(""));
                    row.put("views",        v.path("engagement").path("views").asInt(0));
                    row.put("likes",        v.path("engagement").path("likes").asInt(0));
                    List<ObjectNode> up = uploadedPlatforms.getOrDefault(file, List.of());
                    ArrayNode upArr = m.createArrayNode(); up.forEach(upArr::add);
                    row.set("uploadedTo", upArr);
                    result.add(row);
                }
            }
            return m.writeValueAsString(result);
        } catch (Exception e) { return "[]"; }
    }

    // ── /api/failures ──────────────────────────────────────────────────────

    private static String failuresJson() {
        try {
            // Build filename → thumbnailUrl/source from metadata
            Map<String, String> thumbMap  = new HashMap<>();
            Map<String, String> sourceMap = new HashMap<>();
            for (String src : List.of("tiktok", "dailymotion", "instagram", "bluesky", "reddit")) {
                Path metaFile = Path.of(AppConfig.VIRAL_REELS_DIR, src, "metadata.json");
                if (!Files.exists(metaFile)) continue;
                JsonNode arr = mapper.readTree(metaFile.toFile());
                for (JsonNode v : arr) {
                    String file = v.path("downloadedFile").asText("");
                    if (file.isEmpty()) continue;
                    String rawThumb = v.path("thumbnailUrl").asText("");
                    String thumbUrl = (!rawThumb.isEmpty() && !rawThumb.startsWith("http"))
                            ? "/thumb/" + src + "/" + rawThumb : rawThumb;
                    thumbMap.put(file, thumbUrl);
                    sourceMap.put(file, src);
                }
            }

            // Build workerId → display name map from live workers list
            Map<String, String> workerNames = new HashMap<>();
            for (AccountWorker w : workers) workerNames.put(w.workerId(), w.workerName());

            ArrayNode result = mapper.createArrayNode();
            Set<String> seenLogs = new HashSet<>();
            for (Path p : allLogs()) {
                if (!seenLogs.add(p.toString()) || !Files.exists(p)) continue;
                // Extract workerId from filename: upload_log_worker1.json → worker1
                String fname = p.getFileName().toString();
                String workerId = fname.replace("upload_log_", "").replace(".json", "");
                if (workerId.equals("upload_log")) workerId = "legacy";
                String workerLabel = workerNames.getOrDefault(workerId, workerId);

                JsonNode log = mapper.readTree(p.toFile());
                String wid = workerId;
                String wlabel = workerLabel;
                log.path("failures").fields().forEachRemaining(e -> {
                    String videoFile = e.getKey();
                    for (JsonNode item : e.getValue()) {
                        ObjectNode f = mapper.createObjectNode();
                        f.put("videoFile",    videoFile);
                        f.put("workerId",     wid);
                        f.put("workerName",   wlabel);
                        f.put("source",       sourceMap.getOrDefault(videoFile, ""));
                        f.put("thumbnailUrl", thumbMap.getOrDefault(videoFile, ""));
                        f.put("platform",     item.path("platform").asText(""));
                        f.put("failedAt",     item.path("failedAt").asText(""));
                        f.put("error",        item.path("error").asText(""));
                        f.put("title",        item.path("title").asText(""));
                        result.add(f);
                    }
                });
            }
            // Sort newest first
            List<JsonNode> sorted = new ArrayList<>();
            result.forEach(sorted::add);
            sorted.sort((a, b) -> b.path("failedAt").asText("").compareTo(a.path("failedAt").asText("")));
            ArrayNode out = mapper.createArrayNode();
            sorted.forEach(out::add);
            return mapper.writeValueAsString(out);
        } catch (Exception e) { return "[]"; }
    }

    // ── /api/log — tail of a worker's log (stream not available; use pool size + status) ──

    private static String logLines(HttpExchange ex) {
        try {
            String query = ex.getRequestURI().getQuery();
            String workerId = "worker1";
            if (query != null) for (String kv : query.split("&"))
                if (kv.startsWith("worker=")) workerId = kv.substring(7);

            String wid = workerId;
            ObjectNode result = mapper.createObjectNode();
            result.put("workerId", wid);
            result.put("poolSize", pool.availableCount());
            result.put("claimed",  pool.claimedCount());

            // Find the worker and report its status
            workers.stream().filter(w -> w.workerId().equals(wid)).findFirst().ifPresent(w -> {
                result.put("status",    w.getStatus().name());
                result.put("uploads",   w.uploadCount());
                result.put("lastError", w.lastError());
                result.put("lastRunAt", w.lastRunAt());
            });
            return mapper.writeValueAsString(result);
        } catch (Exception e) { return "{}"; }
    }

    // ── /api/worker/{id}/recent — last 25 upload + failure events ────────

    private static String recentEventsJson(String workerId) {
        try {
            Path logPath = Path.of("./media/upload_log_" + workerId + ".json");
            if (!Files.exists(logPath)) return "[]";
            JsonNode log = mapper.readTree(logPath.toFile());
            List<ObjectNode> entries = new ArrayList<>();

            log.path("uploads").fields().forEachRemaining(e -> {
                String videoFile = e.getKey();
                for (JsonNode item : e.getValue()) {
                    if (!item.isObject()) continue;
                    ObjectNode u = mapper.createObjectNode();
                    u.put("type",      "upload");
                    u.put("videoFile", videoFile);
                    u.put("platform",  item.path("platform").asText(""));
                    u.put("at",        item.path("uploadedAt").asText(""));
                    u.put("title",     item.path("title").asText(""));
                    u.put("hashtags",  item.path("hashtags").asText(""));
                    u.put("url",       item.path("url").asText(""));
                    entries.add(u);
                }
            });

            log.path("failures").fields().forEachRemaining(e -> {
                String videoFile = e.getKey();
                for (JsonNode item : e.getValue()) {
                    ObjectNode u = mapper.createObjectNode();
                    u.put("type",      "failure");
                    u.put("videoFile", videoFile);
                    u.put("platform",  item.path("platform").asText(""));
                    u.put("at",        item.path("failedAt").asText(""));
                    u.put("title",     item.path("title").asText(""));
                    u.put("error",     item.path("error").asText(""));
                    entries.add(u);
                }
            });

            // Run events (start, skip, ok, fail, complete — written by AccountWorker)
            for (JsonNode ev : log.path("runEvents")) {
                ObjectNode u = mapper.createObjectNode();
                u.put("type",     "event");
                u.put("at",       ev.path("at").asText(""));
                u.put("platform", ev.path("platform").asText(""));
                u.put("message",  ev.path("message").asText(""));
                u.put("subtype",  ev.path("type").asText(""));
                entries.add(u);
            }

            // Rate limit events
            log.path("rateLimits").fields().forEachRemaining(e -> {
                JsonNode rl = e.getValue();
                String hitAt    = rl.path("hitAt").asText("");
                String coolUntil = rl.path("coolUntil").asText("");
                if (!coolUntil.isEmpty()) {
                    ObjectNode u = mapper.createObjectNode();
                    u.put("type",      "ratelimit");
                    u.put("platform",  e.getKey());
                    u.put("at",        hitAt.isEmpty() ? coolUntil : hitAt);
                    u.put("resetAt",   coolUntil);
                    u.put("coolUntil", coolUntil);
                    entries.add(u);
                }
            });

            entries.sort((a, b) -> b.path("at").asText("").compareTo(a.path("at").asText("")));
            ArrayNode result = mapper.createArrayNode();
            entries.stream().limit(100).forEach(result::add);
            return mapper.writeValueAsString(result);
        } catch (Exception e) { return "[]"; }
    }

    // ── /api/performance — real platform analytics (background-cached) ───

    private static String performanceJson(boolean forceRefresh) {
        if (forceRefresh) { perfCache = null; anaLog.clear(); }
        if (!perfLoading && perfCache == null) {
            perfLoading = true;
            anaLog.clear();
            perfExec.submit(() -> {
                try   { perfCache = computePerformanceJson(); }
                catch (Exception e) { perfCache = "{}"; System.out.println("[Analytics] Fatal: " + e.getMessage()); }
                finally { perfLoading = false; }
            });
        }
        // Return immediately — null means first fetch not done yet
        if (perfCache == null) return "{\"loading\":true}";
        return perfCache;
    }

    private static String computePerformanceJson() {
        try {
            System.out.println("[Analytics] Starting parallel fetch from all platform APIs...");
            ObjectNode result = mapper.createObjectNode();

            // Build filename → download-source map (bluesky/reddit/dailymotion/twitch)
            Map<String, String> sourceMap = new HashMap<>();
            for (String src : List.of("tiktok", "dailymotion", "instagram", "bluesky", "reddit")) {
                Path mp = Path.of(AppConfig.VIRAL_REELS_DIR, src, "metadata.json");
                if (!Files.exists(mp)) continue;
                try {
                    JsonNode mvs = mapper.readTree(mp.toFile());
                    if (mvs.isArray()) for (JsonNode mv : mvs) {
                        String f = mv.path("downloadedFile").asText("");
                        if (!f.isEmpty()) sourceMap.put(f, src);
                    }
                } catch (Exception ignored) {}
            }

            okhttp3.OkHttpClient http = new okhttp3.OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(15))
                .readTimeout(Duration.ofSeconds(20)).build();

            // Thread-safe result lists — each worker task appends its ObjectNode
            List<ObjectNode> ytList = java.util.Collections.synchronizedList(new ArrayList<>());
            List<ObjectNode> fbList = java.util.Collections.synchronizedList(new ArrayList<>());
            List<ObjectNode> igList = java.util.Collections.synchronizedList(new ArrayList<>());
            List<ObjectNode> dmList = java.util.Collections.synchronizedList(new ArrayList<>());

            java.util.concurrent.ExecutorService exec =
                java.util.concurrent.Executors.newFixedThreadPool(Math.min(8, workerConfigs.length * 4));
            List<java.util.concurrent.CompletableFuture<Void>> futures = new ArrayList<>();

            for (WorkerConfig cfg : workerConfigs) {
                if (!cfg.isEnabled()) continue;

                // Read log once per worker (cheap, local file)
                Path logPath = Path.of("./media/upload_log_" + cfg.id() + ".json");
                JsonNode log;
                try { log = Files.exists(logPath) ? mapper.readTree(logPath.toFile()) : mapper.createObjectNode(); }
                catch (Exception e) { log = mapper.createObjectNode(); }
                final JsonNode workerLog = log;
                final String wid = cfg.id(), wname = cfg.name();

                // ── YouTube — channel stats, cached 24h (one API call per worker per day) ──
                if (cfg.youtube() != null && cfg.youtube().isConfigured()) {
                    final WorkerConfig yCfg = cfg;
                    final String ywid = wid, ywname = wname;
                    futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                        // Skip if YouTube cache is still fresh (< 24h old)
                        if (ytCache != null && java.time.Duration.between(ytCacheFetchedAt, java.time.Instant.now()).toHours() < 24) {
                            System.out.println("[YouTube/" + ywid + "] Using cached analytics (refreshes every 24h).");
                            return;
                        }
                        try {
                            System.out.println("[YouTube/" + ywid + "] Fetching channel stats...");
                            com.google.api.client.json.gson.GsonFactory jf = com.google.api.client.json.gson.GsonFactory.getDefaultInstance();
                            com.google.api.client.http.javanet.NetHttpTransport tr = com.google.api.client.googleapis.javanet.GoogleNetHttpTransport.newTrustedTransport();
                            com.google.api.client.googleapis.auth.oauth2.GoogleClientSecrets secrets =
                                com.google.api.client.googleapis.auth.oauth2.GoogleClientSecrets.load(jf,
                                    new java.io.InputStreamReader(new java.io.FileInputStream(yCfg.youtube().resolvedSecretsFile())));
                            com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeFlow flow =
                                new com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeFlow.Builder(
                                    tr, jf, secrets, List.of("https://www.googleapis.com/auth/youtube.readonly"))
                                .setDataStoreFactory(new com.google.api.client.util.store.FileDataStoreFactory(new java.io.File(yCfg.youtube().tokenDir())))
                                .setAccessType("offline").build();
                            com.google.api.client.auth.oauth2.Credential cred = flow.loadCredential("user");
                            if (cred == null) { System.out.println("[YouTube/" + ywid + "] No stored credential — skipping."); return; }
                            com.google.api.services.youtube.YouTube yt = new com.google.api.services.youtube.YouTube.Builder(tr, jf, cred)
                                .setApplicationName("generator").build();

                            com.google.api.services.youtube.model.ChannelListResponse ch = yt.channels()
                                .list(List.of("statistics", "snippet", "contentDetails")).setMine(true).execute();
                            if (ch.getItems() == null || ch.getItems().isEmpty()) return;

                            com.google.api.services.youtube.model.Channel chan = ch.getItems().get(0);
                            com.google.api.services.youtube.model.ChannelStatistics stats = chan.getStatistics();

                            ObjectNode wn = mapper.createObjectNode();
                            wn.put("workerId", ywid); wn.put("workerName", ywname);
                            wn.put("channelTitle", chan.getSnippet() != null ? chan.getSnippet().getTitle() : ywname);
                            wn.put("subscriberCount", stats.getSubscriberCount() != null ? stats.getSubscriberCount().longValue() : -1L);
                            wn.put("totalViews",      stats.getViewCount()        != null ? stats.getViewCount().longValue()        : 0L);
                            wn.put("videoCount",      stats.getVideoCount()       != null ? stats.getVideoCount().longValue()       : 0L);

                            // ── Build videoId → source map from upload log ──────────────────────
                            java.util.Map<String, String> ytIdToSource = new java.util.HashMap<>();
                            try {
                                java.nio.file.Path logP1 = java.nio.file.Path.of("./media/upload_log_" + ywid + ".json");
                                java.nio.file.Path logP2 = java.nio.file.Path.of("./media/upload_log.json");
                                java.nio.file.Path ytSrcLogPath = java.nio.file.Files.exists(logP1) ? logP1 : logP2;
                                if (java.nio.file.Files.exists(ytSrcLogPath)) {
                                    com.fasterxml.jackson.databind.JsonNode logNode = mapper.readTree(ytSrcLogPath.toFile());
                                    logNode.path("uploads").fields().forEachRemaining(fe -> {
                                        String filename = fe.getKey();
                                        // Determine source from filename
                                        String src = "unknown";
                                        String lower = filename.toLowerCase();
                                        if (lower.contains("bsky_social") || lower.contains("bsky")) {
                                            src = "bluesky";
                                        } else if (lower.contains("instagram") || lower.contains("_ig_")) {
                                            src = "instagram";
                                        } else if (lower.contains("reddit")) {
                                            src = "reddit";
                                        } else {
                                            // last segment after final underscore (before .mp4)
                                            String base = lower.replaceAll("\\.mp4$", "");
                                            String[] parts = base.split("_");
                                            String last = parts[parts.length - 1];
                                            if (last.matches("\\d{15,}")) {
                                                src = "tiktok";
                                            } else if (last.matches("x[a-z0-9]{4,10}")) {
                                                src = "dailymotion";
                                            } else if (last.matches("[a-z0-9]{5,7}")) {
                                                src = "reddit";
                                            }
                                        }
                                        for (com.fasterxml.jackson.databind.JsonNode entry : fe.getValue()) {
                                            String platform = entry.path("platform").asText("");
                                            if (platform.startsWith("youtube")) {
                                                String url = entry.path("url").asText("");
                                                if (!url.isEmpty()) {
                                                    String vid = url.replaceAll(".*/", "").replaceAll(".*=", "");
                                                    if (!vid.isEmpty()) ytIdToSource.put(vid, src);
                                                }
                                            }
                                        }
                                    });
                                }
                            } catch (Exception ignored) {}

                            // ── Fetch per-video stats (uploads playlist → video IDs → statistics) ──
                            com.fasterxml.jackson.databind.node.ArrayNode vidArr = mapper.createArrayNode();
                            try {
                                String uploadsPlaylistId = chan.getContentDetails() != null
                                    && chan.getContentDetails().getRelatedPlaylists() != null
                                    ? chan.getContentDetails().getRelatedPlaylists().getUploads() : null;
                                if (uploadsPlaylistId != null) {
                                    // Step 1: paginate through ALL videos in uploads playlist (1 quota unit per 50 items)
                                    List<String> videoIds = new java.util.ArrayList<>();
                                    String pageToken = null;
                                    do {
                                        com.google.api.services.youtube.YouTube.PlaylistItems.List req = yt.playlistItems()
                                            .list(List.of("contentDetails"))
                                            .setPlaylistId(uploadsPlaylistId)
                                            .setMaxResults(50L);
                                        if (pageToken != null) req.setPageToken(pageToken);
                                        com.google.api.services.youtube.model.PlaylistItemListResponse piResp = req.execute();
                                        if (piResp.getItems() != null) {
                                            for (com.google.api.services.youtube.model.PlaylistItem pi : piResp.getItems()) {
                                                if (pi.getContentDetails() != null && pi.getContentDetails().getVideoId() != null)
                                                    videoIds.add(pi.getContentDetails().getVideoId());
                                            }
                                        }
                                        pageToken = piResp.getNextPageToken();
                                    } while (pageToken != null);

                                    // Step 2: batch fetch in groups of 50 (1 quota unit per batch)
                                    for (int b = 0; b < videoIds.size(); b += 50) {
                                        List<String> batch = videoIds.subList(b, Math.min(b + 50, videoIds.size()));
                                        com.google.api.services.youtube.model.VideoListResponse vResp = yt.videos()
                                            .list(List.of("statistics", "snippet", "contentDetails"))
                                            .setId(batch)
                                            .setMaxResults(50L)
                                            .execute();
                                        if (vResp.getItems() != null) {
                                            for (com.google.api.services.youtube.model.Video v : vResp.getItems()) {
                                                ObjectNode vn = mapper.createObjectNode();
                                                vn.put("id",  v.getId());
                                                if (v.getSnippet() != null) {
                                                    vn.put("title", v.getSnippet().getTitle() != null ? v.getSnippet().getTitle() : "");
                                                    vn.put("at",    v.getSnippet().getPublishedAt() != null ? v.getSnippet().getPublishedAt().toStringRfc3339() : "");
                                                    // Best thumbnail: maxres -> high -> medium -> default
                                                    com.google.api.services.youtube.model.ThumbnailDetails td = v.getSnippet().getThumbnails();
                                                    String thumb = null;
                                                    if (td != null) {
                                                        if (td.getMaxres() != null) thumb = td.getMaxres().getUrl();
                                                        else if (td.getHigh() != null) thumb = td.getHigh().getUrl();
                                                        else if (td.getMedium() != null) thumb = td.getMedium().getUrl();
                                                        else if (td.getDefault() != null) thumb = td.getDefault().getUrl();
                                                    }
                                                    if (thumb != null) vn.put("thumb", thumb);
                                                    // Tags
                                                    if (v.getSnippet().getTags() != null && !v.getSnippet().getTags().isEmpty()) {
                                                        com.fasterxml.jackson.databind.node.ArrayNode tagsArr = mapper.createArrayNode();
                                                        v.getSnippet().getTags().forEach(tagsArr::add);
                                                        vn.set("tags", tagsArr);
                                                    }
                                                }
                                                if (v.getStatistics() != null) {
                                                    vn.put("views",    v.getStatistics().getViewCount()    != null ? v.getStatistics().getViewCount().longValue()    : 0L);
                                                    vn.put("likes",    v.getStatistics().getLikeCount()    != null ? v.getStatistics().getLikeCount().longValue()    : 0L);
                                                    vn.put("comments", v.getStatistics().getCommentCount() != null ? v.getStatistics().getCommentCount().longValue() : 0L);
                                                }
                                                // Duration in seconds (ISO 8601 PT#M#S -> seconds)
                                                if (v.getContentDetails() != null && v.getContentDetails().getDuration() != null) {
                                                    try {
                                                        long dur = java.time.Duration.parse(v.getContentDetails().getDuration()).getSeconds();
                                                        vn.put("durationSecs", dur);
                                                        vn.put("isShort", dur <= 60);
                                                    } catch (Exception ignored) {}
                                                }
                                                vn.put("url", "https://www.youtube.com/watch?v=" + v.getId());
                                                String src = ytIdToSource.getOrDefault(v.getId(), "");
                                                if (!src.isEmpty()) vn.put("source", src);
                                                vidArr.add(vn);
                                            }
                                        }
                                    }
                                }
                            } catch (Exception ve) {
                                System.out.println("[YouTube/" + ywid + "] Video fetch error: " + ve.getMessage());
                            }
                            wn.set("videos", vidArr);
                            synchronized (ytList) { ytList.add(wn); }
                            System.out.println("[YouTube/" + ywid + "] Done — " + stats.getSubscriberCount() + " subscribers, " + vidArr.size() + " videos.");
                        } catch (Exception e) { System.out.println("[YouTube/" + ywid + "] Error: " + e.getMessage()); }
                    }, exec));
                }

                // ── Facebook (parallel) ───────────────────────────────
                if (cfg.facebook() != null && cfg.facebook().isConfigured()) {
                    final WorkerConfig fCfg = cfg;
                    futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                        try {
                            System.out.println("[Facebook/" + wid + "] Fetching page videos...");
                            // Build fbId → source from upload log
                            Map<String, String> fbIdToSource = new HashMap<>();
                            workerLog.path("uploads").fields().forEachRemaining(e -> {
                                String filename = e.getKey();
                                String fileSrc  = sourceMap.getOrDefault(filename, "");
                                for (JsonNode item : e.getValue()) {
                                    if (!item.path("platform").asText("").startsWith("facebook")) continue;
                                    String url = item.path("url").asText("");
                                    String fbId = url.contains("v=") ? url.substring(url.indexOf("v=") + 2) : "";
                                    if (!fbId.isEmpty()) fbIdToSource.put(fbId, fileSrc);
                                }
                            });
                            String pageToken = getFbPageToken(fCfg.facebook().pageId(), fCfg.facebook().userToken(), http);
                            // Fetch page fan count
                            long fanCount = -1;
                            try {
                                okhttp3.Request fanReq = new okhttp3.Request.Builder()
                                    .url("https://graph.facebook.com/v19.0/" + fCfg.facebook().pageId()
                                        + "?fields=fan_count&access_token=" + pageToken)
                                    .get().build();
                                try (okhttp3.Response fanR = http.newCall(fanReq).execute()) {
                                    fanCount = mapper.readTree(fanR.body().string()).path("fan_count").asLong(-1);
                                }
                            } catch (Exception ignored) {}
                            ObjectNode wn = mapper.createObjectNode();
                            wn.put("workerId", wid); wn.put("workerName", wname);
                            ArrayNode videos = mapper.createArrayNode();
                            long totViews = 0, totLikes = 0;
                            // Paginate through ALL videos via cursor
                            String nextUrl = "https://graph.facebook.com/v19.0/" + fCfg.facebook().pageId()
                                + "/videos?fields=id,description,created_time,views,likes.summary(true),comments.summary(true),picture&limit=50&access_token=" + pageToken;
                            while (nextUrl != null) {
                                okhttp3.Request req = new okhttp3.Request.Builder().url(nextUrl).get().build();
                                try (okhttp3.Response r = http.newCall(req).execute()) {
                                    JsonNode json = mapper.readTree(r.body().string());
                                    for (JsonNode v : json.path("data")) {
                                        long views = v.path("views").asLong(0);
                                        long likes = v.path("likes").path("summary").path("total_count").asLong(0);
                                        long coms  = v.path("comments").path("summary").path("total_count").asLong(0);
                                        String desc = v.path("description").asText("");
                                        String fbId = v.path("id").asText("");
                                        ObjectNode vn = mapper.createObjectNode();
                                        vn.put("id", fbId);
                                        vn.put("title", desc.length() > 80 ? desc.substring(0, 80) : desc);
                                        vn.put("views", views); vn.put("likes", likes); vn.put("comments", coms);
                                        vn.put("at", v.path("created_time").asText(""));
                                        vn.put("url", "https://www.facebook.com/watch?v=" + fbId);
                                        vn.put("source", fbIdToSource.getOrDefault(fbId, ""));
                                        String fbPic = v.path("picture").asText("");
                                        if (!fbPic.isEmpty()) vn.put("thumb", fbPic);
                                        videos.add(vn); totViews += views; totLikes += likes;
                                    }
                                    nextUrl = json.path("paging").path("next").asText(null);
                                    if (nextUrl != null && nextUrl.isEmpty()) nextUrl = null;
                                }
                            }
                            List<JsonNode> sorted = new ArrayList<>(); videos.forEach(sorted::add);
                            sorted.sort((a, b) -> Long.compare(b.path("views").asLong(), a.path("views").asLong()));
                            ArrayNode top = mapper.createArrayNode(); sorted.forEach(top::add);
                            wn.put("totalViews", totViews); wn.put("totalLikes", totLikes);
                            wn.put("fanCount", fanCount);
                            wn.set("videos", top); fbList.add(wn);
                            System.out.println("[Facebook/" + wid + "] Done — " + totViews + " total views.");
                        } catch (Exception e) { System.out.println("[Facebook/" + wid + "] Error: " + e.getMessage()); }
                    }, exec));
                }

                // ── Instagram — follower count only (no reliable view analytics) ──
                if (cfg.instagram() != null && cfg.instagram().isConfigured()) {
                    final WorkerConfig fCfg = cfg;
                    futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                        try {
                            System.out.println("[Instagram/" + wid + "] Fetching follower count...");
                            okhttp3.Request req = new okhttp3.Request.Builder()
                                .url("https://graph.facebook.com/v19.0/" + fCfg.instagram().userId()
                                    + "?fields=followers_count,name,username&access_token=" + fCfg.instagram().accessToken())
                                .get().build();
                            ObjectNode wn = mapper.createObjectNode();
                            wn.put("workerId", wid); wn.put("workerName", wname);
                            try (okhttp3.Response r = http.newCall(req).execute()) {
                                String body = r.body().string();
                                JsonNode json = mapper.readTree(body);
                                if (json.has("error")) {
                                    System.out.println("[Instagram/" + wid + "] API error: " + json.path("error").path("message").asText(body));
                                }
                                long fc = json.path("followers_count").asLong(-1);
                                wn.put("followerCount", fc);
                                String uname = json.path("username").asText("");
                                if (!uname.isEmpty()) wn.put("username", uname);
                                System.out.println("[Instagram/" + wid + "] followers_count=" + fc + " username=" + uname);
                            }
                            wn.set("videos", mapper.createArrayNode());
                            igList.add(wn);
                            System.out.println("[Instagram/" + wid + "] Done.");
                        } catch (Exception e) { System.out.println("[Instagram/" + wid + "] Error: " + e.getMessage()); }
                    }, exec));
                }

                // ── Dailymotion (parallel) ────────────────────────────
                if (cfg.dailymotion() != null && cfg.dailymotion().isConfigured()) {
                    final WorkerConfig fCfg = cfg;
                    futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                        try {
                            Path dmTokenPath = Path.of(fCfg.dailymotion().tokenFile());
                            if (!Files.exists(dmTokenPath)) { System.out.println("[Dailymotion/" + wid + "] Token file missing."); return; }
                            JsonNode dmTok = mapper.readTree(dmTokenPath.toFile());
                            String dmAccess = dmTok.path("access_token").asText("");
                            if (dmAccess.isEmpty()) { System.out.println("[Dailymotion/" + wid + "] No access token."); return; }
                            System.out.println("[Dailymotion/" + wid + "] Fetching videos...");
                            // Fetch follower count
                            long dmFollowers = -1;
                            try {
                                okhttp3.Request meReq = new okhttp3.Request.Builder()
                                    .url("https://api.dailymotion.com/me?fields=followers_total&access_token=" + dmAccess)
                                    .get().build();
                                try (okhttp3.Response meR = http.newCall(meReq).execute()) {
                                    dmFollowers = mapper.readTree(meR.body().string()).path("followers_total").asLong(-1);
                                }
                            } catch (Exception ignored) {}
                            ObjectNode wn = mapper.createObjectNode();
                            wn.put("workerId", wid); wn.put("workerName", wname);
                            ArrayNode videos = mapper.createArrayNode();
                            long totViews = 0, totLikes = 0;
                            // Paginate through ALL videos via page param
                            int dmPage = 1;
                            boolean dmHasMore = true;
                            while (dmHasMore) {
                                okhttp3.Request req = new okhttp3.Request.Builder()
                                    .url("https://api.dailymotion.com/me/videos?fields=id,title,views_total,likes_total,comments_total,created_time,thumbnail_360_url,tags&limit=100&page=" + dmPage + "&access_token=" + dmAccess)
                                    .get().build();
                                try (okhttp3.Response r = http.newCall(req).execute()) {
                                    JsonNode json = mapper.readTree(r.body().string());
                                    JsonNode list = json.path("list");
                                    if (!list.isArray() || list.size() == 0) { dmHasMore = false; break; }
                                    for (JsonNode v : list) {
                                        long views = v.path("views_total").asLong(0);
                                        long likes = v.path("likes_total").asLong(0);
                                        long coms  = v.path("comments_total").asLong(0);
                                        ObjectNode vn = mapper.createObjectNode();
                                        vn.put("id", v.path("id").asText(""));
                                        vn.put("title", v.path("title").asText(""));
                                        vn.put("views", views); vn.put("likes", likes); vn.put("comments", coms);
                                        long dmTs = v.path("created_time").asLong(0);
                                        vn.put("at", dmTs > 0 ? java.time.Instant.ofEpochSecond(dmTs).toString() : "");
                                        vn.put("url", "https://www.dailymotion.com/video/" + v.path("id").asText(""));
                                        String dmThumb = v.path("thumbnail_360_url").asText("");
                                        if (!dmThumb.isEmpty()) vn.put("thumb", dmThumb);
                                        JsonNode dmTags = v.path("tags");
                                        if (dmTags.isArray()) vn.set("tags", dmTags);
                                        videos.add(vn); totViews += views; totLikes += likes;
                                    }
                                    dmHasMore = json.path("has_more").asBoolean(false);
                                    dmPage++;
                                }
                            }
                            List<JsonNode> sorted = new ArrayList<>(); videos.forEach(sorted::add);
                            sorted.sort((a, b) -> Long.compare(b.path("views").asLong(), a.path("views").asLong()));
                            ArrayNode top = mapper.createArrayNode(); sorted.forEach(top::add);
                            wn.put("totalViews", totViews); wn.put("totalLikes", totLikes);
                            wn.put("followerCount", dmFollowers);
                            wn.set("videos", top); dmList.add(wn);
                            System.out.println("[Dailymotion/" + wid + "] Done — " + totViews + " total views.");
                        } catch (Exception e) { System.out.println("[Dailymotion/" + wid + "] Error: " + e.getMessage()); }
                    }, exec));
                }
            }

            // Wait for all platform fetches (max 60s)
            System.out.println("[Analytics] Waiting for " + futures.size() + " platform tasks...");
            java.util.concurrent.CompletableFuture.allOf(futures.toArray(new java.util.concurrent.CompletableFuture[0]))
                .get(60, java.util.concurrent.TimeUnit.SECONDS);
            exec.shutdown();

            // YouTube: if tasks used the cache (ytList empty), deserialize from ytCache.
            // If tasks fetched fresh data, save to ytCache for next 24h.
            ArrayNode ytArr;
            if (!ytList.isEmpty()) {
                ytArr = mapper.createArrayNode(); ytList.forEach(ytArr::add);
                ytCache = mapper.writeValueAsString(ytArr);
                ytCacheFetchedAt = java.time.Instant.now();
                long hoursUntilRefresh = 24;
                System.out.println("[YouTube] Analytics cached — next fetch in " + hoursUntilRefresh + "h.");
            } else if (ytCache != null) {
                ytArr = (ArrayNode) mapper.readTree(ytCache);
                long hoursOld = java.time.Duration.between(ytCacheFetchedAt, java.time.Instant.now()).toHours();
                System.out.println("[YouTube] Serving cached analytics (" + hoursOld + "h old, refreshes at " + (24 - hoursOld) + "h).");
            } else {
                ytArr = mapper.createArrayNode();
            }
            ArrayNode fbArr = mapper.createArrayNode(); fbList.forEach(fbArr::add);
            ArrayNode igArr = mapper.createArrayNode(); igList.forEach(igArr::add);
            ArrayNode dmArr = mapper.createArrayNode(); dmList.forEach(dmArr::add);

            result.set("youtube", ytArr); result.set("facebook", fbArr);
            result.set("instagram", igArr); result.set("dailymotion", dmArr);
            System.out.println("[Analytics] All done.");
            return mapper.writeValueAsString(result);
        } catch (Exception e) {
            System.out.println("[Analytics] Fatal error: " + e.getMessage());
            return "{}";
        }
    }

    private static String getFbPageToken(String pageId, String userToken, okhttp3.OkHttpClient http) throws Exception {
        okhttp3.Request req = new okhttp3.Request.Builder()
            .url("https://graph.facebook.com/v19.0/" + pageId + "?fields=access_token&access_token=" + userToken)
            .get().build();
        try (okhttp3.Response r = http.newCall(req).execute()) {
            JsonNode json = mapper.readTree(r.body().string());
            if (json.has("error")) throw new RuntimeException("Token error");
            return json.get("access_token").asText();
        }
    }

    private static YouTube buildYouTubeClient(String tokenDir, String secretsFile) throws Exception {
        var jf = GsonFactory.getDefaultInstance();
        var tr = GoogleNetHttpTransport.newTrustedTransport();
        GoogleClientSecrets secrets = GoogleClientSecrets.load(jf,
            new java.io.InputStreamReader(new java.io.FileInputStream(secretsFile)));
        GoogleAuthorizationCodeFlow flow = new GoogleAuthorizationCodeFlow.Builder(
            tr, jf, secrets, List.of("https://www.googleapis.com/auth/youtube"))
            .setDataStoreFactory(new FileDataStoreFactory(new java.io.File(tokenDir)))
            .setAccessType("offline").build();
        Credential cred = flow.loadCredential("user");
        if (cred == null) throw new RuntimeException("No YouTube credential");
        return new YouTube.Builder(tr, jf, cred).setApplicationName("generator").build();
    }

    private static String extractYouTubeId(String url) {
        if (url == null || url.isEmpty()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("(?:v=|shorts/|youtu\\.be/)([\\w-]{11})").matcher(url);
        return m.find() ? m.group(1) : null;
    }

    // ── /api/platform-stats ───────────────────────────────────────────────

    private static String platformStatsJson() {
        try {
            String today = LocalDate.now().toString();
            ObjectNode result = mapper.createObjectNode();

            for (String plat : AppConfig.PLATFORM_LIMITS.keySet()) {
                ObjectNode platNode = mapper.createObjectNode();
                int totalAll = 0, totalToday = 0, totalFailed = 0;
                ArrayNode workersArr = mapper.createArrayNode();

                for (AccountWorker w : workers) {
                    Path logPath = Path.of("./media/upload_log_" + w.workerId() + ".json");
                    int wTotal = 0, wToday = 0, wFailed = 0;
                    String lastUpload = "";
                    int[] last7 = new int[7];

                    if (Files.exists(logPath)) {
                        JsonNode log = mapper.readTree(logPath.toFile());

                        // All-time count from uploads
                        for (JsonNode fileUploads : log.path("uploads")) {
                            for (JsonNode item : fileUploads) {
                                if (plat.equals(item.path("platform").asText(""))) {
                                    wTotal++;
                                    String at = item.path("uploadedAt").asText("");
                                    if (!at.isEmpty() && at.compareTo(lastUpload) > 0) lastUpload = at;
                                    try {
                                        String d = Instant.parse(at).atZone(ZoneId.systemDefault()).toLocalDate().toString();
                                        if (today.equals(d)) wToday++;
                                    } catch (Exception ignored) {}
                                }
                            }
                        }

                        // Failures
                        for (JsonNode failList : log.path("failures")) {
                            for (JsonNode item : failList) {
                                if (plat.equals(item.path("platform").asText(""))) wFailed++;
                            }
                        }

                        // Last 7 days from daily counters
                        for (int i = 0; i < 7; i++) {
                            String d = LocalDate.now().minusDays(6 - i).toString();
                            last7[i] = log.path("daily").path(d).path(plat).asInt(0);
                        }
                    }

                    ArrayNode last7Node = mapper.createArrayNode();
                    for (int v : last7) last7Node.add(v);

                    ObjectNode wn = mapper.createObjectNode();
                    wn.put("id",         w.workerId());
                    wn.put("name",       w.workerName());
                    wn.put("total",      wTotal);
                    wn.put("today",      wToday);
                    wn.put("failed",     wFailed);
                    wn.put("lastUpload", lastUpload);
                    wn.set("last7",      last7Node);
                    workersArr.add(wn);

                    totalAll   += wTotal;
                    totalToday += wToday;
                    totalFailed += wFailed;
                }

                platNode.put("totalAll",   totalAll);
                platNode.put("totalToday", totalToday);
                platNode.put("totalFailed",totalFailed);
                platNode.set("workers",    workersArr);
                result.set(plat, platNode);
            }
            return mapper.writeValueAsString(result);
        } catch (Exception e) { return "{}"; }
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private static List<Path> allLogs() {
        List<Path> logs = new ArrayList<>();
        logs.add(Path.of("./media/upload_log.json")); // legacy
        for (AccountWorker w : workers)
            logs.add(Path.of("./media/upload_log_" + w.workerId() + ".json"));
        return logs;
    }

    // ── HTML Dashboard ────────────────────────────────────────────────────

    private static String dashboardHtml() {
        return dashHtml1() + dashHtml1b() + dashHtml2() + dashHtml3();
    }

    private static String dashHtml1() {
        return """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Generator Dashboard</title>
<link rel="icon" href="data:image/svg+xml,<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 100 100'><rect width='100' height='100' rx='18' fill='%231a1a2e'/><polygon points='35,25 35,75 75,50' fill='none' stroke='%23fff' stroke-width='6' stroke-linejoin='round'/><rect x='20' y='82' width='60' height='5' rx='2' fill='%23e94560'/></svg>">
<style>
* { box-sizing: border-box; margin: 0; padding: 0; }
html { font-size: 17px; }
body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif;
       background: #0d0d1a; color: #e0e0f0; min-height: 100vh; font-size: 1rem; }

/* ── Header ─────────────────────────────────────────────────────────── */
header { background: #1a1a2e; padding: 10px 20px; display: flex; align-items: center;
         gap: 12px; border-bottom: 2px solid #e94560; }
.logo { font-size: 1.1rem; font-weight: 800; color: #fff; letter-spacing: 3px; white-space: nowrap; }
.logo span { color: #e94560; }
.header-stats { display: flex; gap: 16px; flex-wrap: wrap; font-size: 0.78rem; color: #888; }
.header-stats .hs { display: flex; flex-direction: column; align-items: center; line-height: 1.2; }
.header-stats .hs b { font-size: 1.1rem; color: #e0e0f0; }
.header-stats .hs i { font-size: 0.68rem; color: #555; font-style: normal; }
.sched-pill { margin-left: auto; display: flex; align-items: center; gap: 8px; }
.sched-dot { width: 8px; height: 8px; border-radius: 50%; }
.sched-dot.on  { background: #4caf50; box-shadow: 0 0 6px #4caf50; }
.sched-dot.off { background: #555; }
.sched-label { font-size: 0.75rem; color: #888; }
#btn-sched { padding: 5px 12px; border-radius: 20px; border: 1px solid #e94560;
             background: transparent; color: #e94560; cursor: pointer; font-size: 0.75rem;
             font-weight: 600; }
#btn-sched:hover { background: #e94560; color: #fff; }
#btn-sched.paused { border-color: #4caf50; color: #4caf50; }
#btn-sched.paused:hover { background: #4caf50; color: #fff; }

/* ── Tabs ────────────────────────────────────────────────────────────── */
.tab-bar { background: #1a1a2e; padding: 0 20px; border-bottom: 1px solid #1e1e36;
           display: flex; gap: 2px; }
.tab { padding: 10px 18px; cursor: pointer; font-size: 0.88rem; color: #666;
       border-bottom: 2px solid transparent; transition: color .2s; user-select: none; }
.tab:hover { color: #aaa; }
.tab.active { color: #e94560; border-bottom-color: #e94560; }

/* ── Content ──────────────────────────────────────────────────────────── */
.content { padding: 16px 20px; }
.panel { display: none; }
.panel.active { display: block; }

/* ── Global controls bar ──────────────────────────────────────────────── */
.ctrl-bar { display: flex; align-items: center; gap: 8px; margin-bottom: 14px;
            flex-wrap: wrap; }
.ctrl-bar .info-pill { font-size: 0.75rem; color: #555; background: #1a1a2e;
                       padding: 4px 10px; border-radius: 12px; }
.divider { width: 1px; height: 22px; background: #2a2a4a; }

/* ── Worker cards grid ────────────────────────────────────────────────── */
.workers { display: grid; grid-template-columns: repeat(auto-fill, minmax(310px, 1fr)); gap: 14px; }
.worker-card { background: #141428; border-radius: 12px; padding: 16px;
               border: 1px solid #1e1e3a; display: flex; flex-direction: column; gap: 10px; }
.worker-card.running { border-color: #2a4a2a; }
.worker-card.error   { border-color: #4a1a1a; }

.wh { display: flex; align-items: center; gap: 8px; }
.thread-icon { width: 32px; height: 32px; border-radius: 8px; background: #1e1e40;
               display: flex; align-items: center; justify-content: center;
               font-size: 1rem; flex-shrink: 0; }
.thread-title { font-size: 0.95rem; font-weight: 700; }
.thread-id    { font-size: 0.7rem; color: #555; }
.badge { font-size: 0.74rem; padding: 2px 8px; border-radius: 8px; font-weight: 700;
         letter-spacing: .5px; margin-left: auto; flex-shrink: 0; }
.badge.IDLE     { background: #0e2a0e; color: #4caf50; }
.badge.RUNNING  { background: #0e2a0e; color: #8bc34a; animation: pulse 1.2s infinite; }
.badge.STOPPING { background: #2a1a00; color: #ff9800; }
.badge.ERROR    { background: #2a0a0a; color: #ef5350; }
.badge.DISABLED { background: #1a1a1a; color: #444; }
@keyframes pulse { 0%,100%{opacity:1} 50%{opacity:.4} }

/* ── Platform bars ────────────────────────────────────────────────────── */
.plat-section { display: flex; flex-direction: column; gap: 4px; }
.plat-row { display: flex; align-items: center; gap: 6px; }
.plat-ico  { width: 20px; flex-shrink: 0; display: flex; align-items: center; justify-content: center; }
.plat-name { font-size: 0.78rem; color: #666; width: 96px; flex-shrink: 0; }
.bar-track { flex: 1; height: 6px; background: #1e1e40; border-radius: 3px; overflow: hidden; }
.bar-fill  { height: 100%; border-radius: 3px; transition: width .4s; background: #e94560; }
.bar-fill.full { background: #333 !important; }
.bar-n { font-size: 0.68rem; color: #555; width: 28px; text-align: right; flex-shrink: 0; }

/* ── Worker meta ──────────────────────────────────────────────────────── */
.wmeta { font-size: 0.78rem; color: #555; display: flex; flex-direction: column; gap: 2px; }
.wmeta .mrow { display: flex; align-items: center; gap: 5px; }
.wmeta .mrow .mi { font-size: 0.75rem; }
.wmeta .err { color: #ef5350; }
.next-run { font-size: 0.72rem; color: #4caf50; }

/* ── Log area ────────────────────────────────────────────────────────── */
.log-area { background: #0a0a18; border-radius: 6px; padding: 8px 10px;
            font-family: 'SF Mono', 'Fira Code', monospace; font-size: 0.68rem;
            color: #556; height: 80px; overflow-y: auto; line-height: 1.5;
            border: 1px solid #1a1a30; }
.log-area .lok  { color: #4caf50; }
.log-area .lerr { color: #ef5350; }
.log-area .lwrn { color: #ff9800; }

/* ── Worker buttons ───────────────────────────────────────────────────── */
.wbtns { display: flex; gap: 6px; flex-wrap: wrap; }
.btn { padding: 6px 14px; border-radius: 6px; border: none; cursor: pointer;
       font-size: 0.82rem; font-weight: 600; transition: opacity .15s; }
.btn:hover { opacity: .82; }
.btn-run     { background: #e94560; color: #fff; }
.btn-force   { background: #e65c00; color: #fff; }
.btn-stop         { background: #1e1e3a; color: #888; border: 1px solid #2a2a4a; }
.btn-stop-active  { background: #3a1a1a; color: #ef5350; border: 1px solid #ef5350; }
.btn:disabled     { opacity: 0.35; cursor: not-allowed; }
.btn-all     { background: #1a3050; color: #64b5f6; }
.btn-sched   { background: transparent; border: 1px solid #e94560; color: #e94560; }
/* ── Toggle switch ───────────────────────────────────────────────────── */
.toggle { position: relative; display: inline-block; width: 38px; height: 22px;
          flex-shrink: 0; margin-left: auto; }
.toggle input { opacity: 0; width: 0; height: 0; }
.toggle-slider { position: absolute; cursor: pointer; inset: 0; background: #2a2a4a;
                 border-radius: 22px; transition: background .25s; }
.toggle-slider:before { content: ''; position: absolute; width: 16px; height: 16px;
                         left: 3px; top: 3px; background: #555; border-radius: 50%;
                         transition: transform .25s, background .25s; }
.toggle input:checked + .toggle-slider { background: #4caf50; }
.toggle input:checked + .toggle-slider:before { transform: translateX(16px); background: #fff; }

/* ── Disabled card ───────────────────────────────────────────────────── */
.worker-card.disabled-card { border-color: #1a1a2e !important; }
.worker-card.disabled-card .plat-section,
.worker-card.disabled-card .wmeta,
.worker-card.disabled-card .wbtns,
.worker-card.disabled-card .badge,
.worker-card.disabled-card .thread-icon,
.worker-card.disabled-card .thread-title,
.worker-card.disabled-card .thread-id { opacity: 0.3; filter: grayscale(0.8); }

/* ── Tables ────────────────────────────────────────────────────────────── */
table { width: 100%; border-collapse: collapse; font-size: 0.88rem; }
th { background: #141428; padding: 7px 10px; text-align: left; color: #555;
     border-bottom: 1px solid #1e1e36; font-weight: 600; }
td { padding: 7px 10px; border-bottom: 1px solid #111124; vertical-align: top; }
tr:hover td { background: #111122; }
.url-link { color: #64b5f6; text-decoration: none; word-break: break-all; }
.url-link:hover { text-decoration: underline; }
.thumb { width: 80px; height: 45px; object-fit: cover; border-radius: 5px;
         display: block; cursor: pointer; transition: opacity .15s; }
.thumb:hover { opacity: .8; }
.thumb-ph { width: 80px; height: 45px; background: #141428; border-radius: 5px;
            display: flex; align-items: center; justify-content: center; }
.plat-tag { display: inline-flex; align-items: center; gap: 3px; padding: 1px 6px;
            border-radius: 8px; font-size: 0.68rem; background: #1a2a40; color: #90caf9;
            margin: 1px 1px; }
.date-hdr { background: #0d0d1e; color: #444; padding: 5px 10px;
            font-size: 0.7rem; font-weight: 700; letter-spacing: 1px; }
.src-badge { display:inline-block; padding:1px 6px; border-radius:6px; font-size:.62rem;
             font-weight:700; text-transform:uppercase; letter-spacing:.5px; margin-left:4px; }
.src-reddit { background:#1a1008; color:#ff6314; }
.src-bluesky { background:#06101a; color:#0085ff; }
.src-dailymotion { background:#060f1a; color:#0066dc; }
.fail-row td { background: #130808; }

/* ── Pool stats ─────────────────────────────────────────────────────── */
.pool-row { display: flex; gap: 12px; margin-bottom: 14px; flex-wrap: wrap; }
.pstat { background: #141428; border-radius: 8px; padding: 10px 16px; flex: 1;
         min-width: 100px; text-align: center; }
.pstat b { display: block; font-size: 1.4rem; color: #e0e0f0; }
.pstat s { font-size: 0.72rem; color: #555; font-style: normal; text-decoration: none; }

/* ── Platform Stats tab ──────────────────────────────────────────────── */
.plat-stats-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(320px, 1fr)); gap: 16px; }
.ps-card { background: #141428; border-radius: 14px; padding: 18px; border: 1px solid #1e1e3a;
           display: flex; flex-direction: column; gap: 12px; }
.ps-header { display: flex; align-items: center; gap: 10px; }
.ps-icon { width: 36px; height: 36px; border-radius: 10px; background: #1e1e40;
           display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.ps-title { font-size: 0.95rem; font-weight: 700; }
.ps-totals { display: flex; gap: 10px; margin-left: auto; }
.ps-big { font-size: 1.3rem; font-weight: 800; color: #e0e0f0; line-height: 1; }
.ps-sub { font-size: 0.72rem; color: #888; margin-top: 2px; text-align: center; }
.ps-num { display: flex; flex-direction: column; align-items: center; }

.ps-worker-row { display: flex; flex-direction: column; gap: 5px; }
.ps-wrow { display: flex; align-items: center; gap: 8px; }
.ps-wdot { width: 8px; height: 8px; border-radius: 50%; flex-shrink: 0; }
.ps-wname { font-size: 0.72rem; color: #666; width: 100px; flex-shrink: 0; }
.ps-wbar-track { flex: 1; height: 5px; background: #1e1e40; border-radius: 3px; overflow: hidden; }
.ps-wbar-fill  { height: 100%; border-radius: 3px; }
.ps-wcount { font-size: 0.7rem; color: #aaa; width: 20px; text-align: right; flex-shrink: 0; }

.ps-history { display: flex; gap: 3px; align-items: flex-end; height: 28px; }
.ps-day { flex: 1; border-radius: 2px 2px 0 0; min-height: 2px; transition: opacity .2s; }
.ps-day:hover { opacity: .7; }
.ps-history-label { display: flex; justify-content: space-between;
                    font-size: 0.68rem; color: #666; margin-top: 2px; }
.ps-fail-badge { font-size: 0.65rem; color: #ef5350; background: #2a0a0a;
                 padding: 2px 7px; border-radius: 8px; }
.ps-today-badge { font-size: 0.65rem; color: #4caf50; background: #0a2a0a;
                  padding: 2px 7px; border-radius: 8px; }

/* ── Live Stats tab ──────────────────────────────────────────────────── */
.live-section { margin-bottom: 28px; }
.live-plat-header { display: flex; align-items: center; gap: 12px; margin-bottom: 14px;
                    padding-bottom: 10px; border-bottom: 1px solid #1e1e36; }
.live-plat-icon { width: 32px; height: 32px; border-radius: 8px; background: #1e1e40;
                  display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.live-plat-name { font-size: 1.05rem; font-weight: 700; }
.live-plat-totals { display: flex; gap: 20px; margin-left: auto; }
.live-stat { display: flex; flex-direction: column; align-items: center; }
.live-stat b { font-size: 1.15rem; font-weight: 800; color: #e0e0f0; }
.live-stat span { font-size: 0.72rem; color: #888; margin-top: 2px; }
.live-worker-section { margin-bottom: 20px; }
.live-worker-name { font-size: 0.8rem; font-weight: 700; color: #888; margin-bottom: 10px;
                    display: flex; align-items: center; gap: 6px; }
.live-videos-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(200px, 1fr)); gap: 10px; }
.live-video-card { background: #141428; border-radius: 10px; padding: 10px; border: 1px solid #1e1e3a;
                   display: flex; flex-direction: column; gap: 6px; transition: border-color .2s; }
.live-video-card:hover { border-color: #2a2a5a; }
.live-video-thumb { width: 100%; height: 88px; object-fit: cover; border-radius: 6px; display: block; }
.live-video-thumb-ph { width: 100%; height: 88px; background: #1e1e40; border-radius: 6px;
                        display: flex; align-items: center; justify-content: center; }
.live-video-title { font-size: 0.78rem; line-height: 1.4; color: #ccc; max-height: 2.8em;
                    overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; }
.live-eng-row { display: flex; gap: 8px; }
.live-eng { display: flex; align-items: center; gap: 2px; font-size: 0.72rem; color: #888; }
.live-eng b { color: #bbb; font-weight: 700; }
.live-eng-bar-track { height: 3px; background: #1e1e40; border-radius: 2px; overflow: hidden; }
.live-eng-bar-fill  { height: 100%; border-radius: 2px; transition: width .4s; }
.live-empty { color: #777; font-size: 0.85rem; padding: 48px; text-align: center; }

/* ── Analytics inner tabs ────────────────────────────────────────────── */
.ana-inner-tab-bar { display: flex; gap: 2px; margin-bottom: 14px; border-bottom: 1px solid #1e1e36; }
.ana-inner-tab { padding: 7px 16px; cursor: pointer; font-size: 0.85rem; color: #888;
                 border-bottom: 2px solid transparent; user-select: none; transition: color .2s;
                 display: flex; align-items: center; gap: 5px; }
.ana-inner-tab:hover { color: #ccc; }
.ana-inner-tab.active { color: #e0e0f0; border-bottom-color: #e0e0f0; }
.ana-refresh-bar { display: flex; align-items: center; gap: 10px; margin-bottom: 14px; }
.ana-load-btn { padding: 8px 18px; border-radius: 8px; border: 1px solid #2a2a5a; background: #141428;
                color: #aaa; cursor: pointer; font-size: 0.8rem; font-weight: 600; }
.ana-load-btn:hover { border-color: #4a4a8a; color: #e0e0f0; }
.ana-refresh-btn { padding: 5px 12px; border-radius: 6px; border: 1px solid #2a2a5a; background: transparent;
                   color: #666; cursor: pointer; font-size: 0.75rem; }
.ana-refresh-btn:hover { color: #aaa; border-color: #4a4a8a; }
.ana-fetched-at { font-size: 0.72rem; color: #666; }

/* ── Analytics tab ───────────────────────────────────────────────────── */
.ana-overview { display: grid; grid-template-columns: repeat(auto-fill, minmax(200px,1fr));
                gap: 12px; margin-bottom: 22px; }
.ana-overview-card { background: #141428; border-radius: 12px; padding: 14px 16px;
                     border: 1px solid #1e1e3a; transition: border-color .2s, background .2s; }
.ana-overview-card:hover { background: #1a1a34; border-color: #2a2a5a; }
.ana-ov-active { background: #181830 !important; border-color: #3a3a6a !important; }
.ana-refresh-card { display: flex; flex-direction: column; align-items: center;
                    justify-content: center; min-height: 80px; border-color: #1e1e3a !important; }
.ana-refresh-card:hover { background: #1a1a34 !important; }
.ana-ov-name { font-size: 0.85rem; font-weight: 700; color: #999; margin-bottom: 10px;
               display: flex; align-items: center; gap: 6px; }
.ana-ov-stats { display: flex; gap: 16px; }
.ana-ov-stat { display: flex; flex-direction: column; }
.ana-ov-stat b { font-size: 1.25rem; font-weight: 800; line-height: 1.1; }
.ana-ov-stat span { font-size: 0.72rem; color: #888; margin-top: 2px; }

.ana-section-title { font-size: 0.9rem; font-weight: 700; color: #aaa;
                     display: flex; align-items: center; gap: 6px; margin-bottom: 12px; }
.ana-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(260px,1fr));
            gap: 12px; margin-bottom: 8px; }
.ana-card { background: #141428; border-radius: 12px; padding: 14px 16px;
            border: 1px solid #1e1e3a; }
.ana-card-wide { grid-column: span 2; }
@media (max-width: 640px) { .ana-card-wide { grid-column: span 1; } }
.ana-card-title { font-size: 0.88rem; font-weight: 700; color: #ddd; margin-bottom: 2px; }
.ana-card-sub { font-size: 0.72rem; color: #888; }
.ana-insight { font-size: 0.75rem; color: #999; margin-top: 6px; }
.ana-row { display: flex; align-items: center; gap: 6px; margin-bottom: 5px; }
.ana-label { font-size: 0.75rem; overflow: hidden; white-space: nowrap; text-overflow: ellipsis;
             flex-shrink: 0; }
.ana-bar-track { flex: 1; height: 5px; background: #1e1e40; border-radius: 3px; overflow: hidden; }
.ana-bar-fill  { height: 100%; border-radius: 3px; }
.ana-val { font-size: 0.75rem; text-align: right; flex-shrink: 0; }
.ana-sub-row { margin-bottom: 16px; }
.ana-sub-row:last-child { margin-bottom: 0; }
.ana-sub-name { font-size: 0.8rem; font-weight: 700; }
.ana-plat-tile { flex:1; background:#0d0d22; border:1px solid #1e1e3a; border-radius:10px 10px 0 0; padding:16px; cursor:pointer; transition:background .15s,border-color .15s; min-width:110px; }
.ana-plat-tile:hover { background:#111128; }
.ana-plat-active { background:#0f0f1e !important; border-color:#2a2a5a !important; }

/* ── Shared log section ──────────────────────────────────────────────── */
.log-section { margin-top: 16px; background: #0a0a18; border-radius: 10px;
               border: 1px solid #1a1a30; overflow: hidden; }
.log-tab-bar { display: flex; background: #111120; border-bottom: 1px solid #1a1a30;
               padding: 0 8px; gap: 2px; flex-wrap: wrap; }
.log-tab { padding: 7px 14px; cursor: pointer; font-size: 0.78rem; color: #555;
           border-bottom: 2px solid transparent; user-select: none; transition: color .2s; white-space: nowrap; }
.log-tab:hover { color: #aaa; }
.log-tab.active { color: #e94560; border-bottom-color: #e94560; }
.log-pane { font-family: 'SF Mono', 'Fira Code', monospace; font-size: 0.78rem;
            color: #556; padding: 10px 14px; height: 280px; overflow-y: auto; line-height: 1.6; }
.log-pane .lok  { color: #4caf50; }
.log-pane .lerr { color: #ef5350; }
.log-pane .lwrn { color: #ff9800; }
.log-link { color: #64b5f6; text-decoration: none; }
.log-link:hover { text-decoration: underline; }
</style>
</head>
<body>
<header>
  <div class="logo">▶ GENE<span>RATOR</span></div>
  <div class="header-stats">
    <div class="hs"><b id="hs-today">-</b><i>today</i></div>
    <div class="hs"><b id="hs-week">-</b><i>this week</i></div>
    <div class="hs"><b id="hs-all">-</b><i>all-time</i></div>
    <div class="hs"><b id="hs-fail" style="color:#ef5350">-</b><i>failures</i></div>
    <div class="hs"><b id="hs-dl">-</b><i>downloads</i></div>
    <div class="hs"><b id="hs-pool">-</b><i>pool</i></div>
    <div class="hs"><b id="hs-active">-</b><i>active</i></div>
  </div>
  <div class="sched-pill">
    <div class="sched-dot on" id="sched-dot"></div>
    <span class="sched-label" id="sched-label">Scheduler: ON</span>
    <button id="btn-sched" onclick="toggleScheduler()">Pause</button>
  </div>
</header>

<div class="tab-bar">
  <div class="tab active" data-tab="workers"   onclick="switchTab('workers')">🖥 Threads</div>
  <div class="tab"        data-tab="uploads"   onclick="switchTab('uploads')">⬆ Uploads</div>
  <div class="tab"        data-tab="downloads" onclick="switchTab('downloads')">📦 Pool</div>
  <div class="tab"        data-tab="history"   onclick="switchTab('history')">📜 History</div>
  <div class="tab"        data-tab="failures"  onclick="switchTab('failures')">⚠️ Failures</div>
  <div class="tab"        data-tab="platforms" onclick="switchTab('platforms')">📊 Platforms</div>
  <div class="tab"        data-tab="live"      onclick="switchTab('live')">📡 Live</div>
  <div class="tab"        data-tab="analytics" onclick="switchTab('analytics')">📈 Analytics</div>
</div>

<div class="content">

  <!-- Threads tab -->
  <div class="panel active" id="tab-workers">
    <div class="ctrl-bar">
      <button class="btn btn-all"  onclick="runAll()">▶ Run All Threads</button>
      <button class="btn btn-stop" onclick="stopAll()">⏹ Stop All</button>
      <div class="divider"></div>
      <span class="info-pill" id="pool-pill">Pool: loading…</span>
      <span class="info-pill" id="sched-next-pill"></span>
    </div>
    <div class="workers" id="workers-grid"></div>
    <div class="log-section" id="log-section" style="display:none">
      <div class="log-tab-bar" id="log-tab-bar"></div>
      <div class="log-pane" id="log-pane"></div>
    </div>
  </div>

  <!-- Uploads tab -->
  <div class="panel" id="tab-uploads">
    <table><thead><tr><th></th><th>Worker</th><th>Platform</th><th>Title</th><th>File</th><th>Time</th></tr></thead>
    <tbody id="uploads-body"></tbody></table>
  </div>

  <!-- Pool tab -->
  <div class="panel" id="tab-downloads">
    <div class="pool-row">
      <div class="pstat"><b id="pool-total">-</b><s>total</s></div>
      <div class="pstat"><b id="pool-fresh">-</b><s>not uploaded</s></div>
      <div class="pstat"><b id="pool-partial">-</b><s>partial</s></div>
      <div class="pstat"><b id="pool-done">-</b><s>fully uploaded</s></div>
    </div>
    <table><thead><tr><th></th><th>Source</th><th>Author</th><th>Title</th><th>⏱</th><th>👁 Views</th><th>❤️ Likes</th><th>Size</th><th>Downloaded</th><th>Uploaded to</th></tr></thead>
    <tbody id="pool-body"></tbody></table>
  </div>

  <!-- History tab -->
  <div class="panel" id="tab-history">
    <table><thead><tr><th></th><th>Src</th><th>Title</th><th>Hashtags</th><th>Platforms</th><th>Last upload</th></tr></thead>
    <tbody id="hist-body"></tbody></table>
  </div>

  <!-- Platform Stats tab -->
  <div class="panel" id="tab-platforms">
    <div class="plat-stats-grid" id="plat-stats-grid"></div>
  </div>

  <!-- Analytics tab -->
  <div class="panel" id="tab-analytics">
    <div id="ana-content"><div class="live-empty">Click the tab to load analytics…</div></div>
  </div>

  <!-- Live Stats tab -->
  <div class="panel" id="tab-live">
    <div id="live-content"><div class="live-empty">Click the tab to load analytics…</div></div>
  </div>

  <!-- Failures tab -->
  <div class="panel" id="tab-failures">
    <div style="display:flex;align-items:center;gap:12px;margin-bottom:8px">
      <span id="fail-count" style="font-size:.8rem;color:#888"></span>
      <select id="fail-filter-worker" onchange="renderFailures()" style="font-size:.75rem;background:#1e1e2e;color:#ccc;border:1px solid #333;border-radius:4px;padding:2px 6px">
        <option value="">All workers</option>
      </select>
      <select id="fail-filter-plat" onchange="renderFailures()" style="font-size:.75rem;background:#1e1e2e;color:#ccc;border:1px solid #333;border-radius:4px;padding:2px 6px">
        <option value="">All platforms</option>
      </select>
    </div>
    <table><thead><tr><th></th><th>Worker</th><th>Src</th><th>Platform</th><th>Title / Error</th><th>Failed at</th></tr></thead>
    <tbody id="fail-body"></tbody></table>
  </div>
</div>

<script>
// Platform display config: [favicon-url, css-class, short label]
const FAVICON = 'https://www.google.com/s2/favicons?sz=16&domain=';
const PLAT = {
  'youtube-short':  [FAVICON+'youtube.com',     'yt', 'YT Short'],
  'youtube-video':  [FAVICON+'youtube.com',     'yt', 'YT Video'],
  'instagram-reel': [FAVICON+'instagram.com',   'ig', 'IG Reel'],
  'facebook-reel':  [FAVICON+'facebook.com',    'fb', 'FB Reel'],
  'facebook-video': [FAVICON+'facebook.com',    'fb', 'FB Video'],
  'dailymotion':    [FAVICON+'dailymotion.com', 'dm', 'Dailymotion'],
  // 'snapchat':    [FAVICON+'snapchat.com',    'sc', 'Snapchat'],  // disabled
};
const PLAT_KEYS = Object.keys(PLAT);

// Thread icons rotation
const THREAD_ICONS = ['🔵','🟣','🟡','🟠','🔴','⚫'];

let schedulerPaused = false;
let activeLogTab = null;
// Per-worker log lines (in-memory, populated from status)
const workerLogs = {};
// Cached recent events from server, updated each refresh
const recentEventsCache = {};

function switchTab(name) {
  document.querySelectorAll('.tab').forEach(t => t.classList.toggle('active', t.dataset.tab === name));
  document.querySelectorAll('.panel').forEach(p => p.classList.toggle('active', p.id === 'tab-' + name));
  if (name === 'uploads')   loadUploads();
  if (name === 'downloads') loadPool();
  if (name === 'history')   loadHistory();
  if (name === 'failures')  loadFailures();
  if (name === 'platforms') loadPlatformStats();
  if (name === 'live')      loadPerformance();
  if (name === 'analytics') loadAnalytics();
}

async function api(path) {
  try { const r = await fetch(path); return await r.json(); }
  catch(e) { return null; }
}

// ── Scheduler toggle ──────────────────────────────────────────────────
async function toggleScheduler() {
  const s = schedulerPaused ? await api('/api/scheduler/resume') : await api('/api/scheduler/pause');
  if (s) updateSchedUI(s.paused);
}
function updateSchedUI(paused) {
  schedulerPaused = paused;
  const dot = document.getElementById('sched-dot');
  const lbl = document.getElementById('sched-label');
  const btn = document.getElementById('btn-sched');
  dot.className = 'sched-dot ' + (paused ? 'off' : 'on');
  lbl.textContent = 'Scheduler: ' + (paused ? 'PAUSED' : 'ON');
  btn.textContent = paused ? 'Resume' : 'Pause';
  btn.className   = paused ? 'paused' : '';
  btn.id = 'btn-sched';
}

// ── Stats ─────────────────────────────────────────────────────────────
async function loadStats() {
  const s = await api('/api/stats');
  if (!s) return;
  set('hs-today',  s.totalToday     || 0);
  set('hs-week',   s.totalWeek      || 0);
  set('hs-all',    s.totalAll       || 0);
  set('hs-fail',   s.failures       || 0);
  set('hs-dl',     s.totalDownloads || 0);
  set('hs-active', (s.activeWorkers||0) + '/' + (s.workerCount||0));
  // pool pill updated from workers
}

// ── Workers / Threads ─────────────────────────────────────────────────
async function loadWorkers() {
  const tabForFetch = activeLogTab || 'worker1';
  const [ws, sched, log, recentEvents] = await Promise.all([
    api('/api/workers'),
    api('/api/scheduler/status'),
    api('/api/log?worker=worker1'),
    api('/api/worker/' + tabForFetch + '/recent'),
  ]);
  if (!ws) return;
  window._lastWorkers = ws;
  if (recentEvents) recentEventsCache[tabForFetch] = recentEvents;

  if (sched) updateSchedUI(sched.paused);

  // Pool pill
  if (log) {
    set('hs-pool', log.poolSize || 0);
    document.getElementById('pool-pill').textContent =
      `🎬 Pool: ${log.poolSize||0} available · ${log.claimed||0} claimed`;
  }

  // Next scheduled fire across all workers
  if (sched && sched.nextRuns) {
    const soonest = sched.nextRuns.reduce((min, r) => (!min || r.nextRunAt < min) ? r.nextRunAt : min, 0);
    if (soonest > 0) {
      const diff = Math.max(0, Math.round((soonest - Date.now()) / 60000));
      document.getElementById('sched-next-pill').textContent =
        `⏰ Next scheduled: ${diff}m`;
    }
  }

  const grid = document.getElementById('workers-grid');
  buildLogSection(ws);
  grid.innerHTML = ws.map((w, idx) => {
    const budget = w.budget || {};
    const bars = PLAT_KEYS.map(p => {
      const cfg      = PLAT[p];
      const b        = budget[p] || {used:0, max:1, attempts:[]};
      const used     = b.used || 0;
      const max      = b.max > 0 ? b.max : 1;
      const attempts = b.attempts || [];
      const overload = used > max;
      const complete = !overload && used >= max;
      const trackBorder = overload ? '1px solid #ff9800' : complete ? '1px solid #2196f3' : 'none';
      const segW = (100 / max).toFixed(2);
      const segs = attempts.map(r =>
        `<div style="width:${segW}%;height:100%;background:${r==='ok'?(overload?'#ff9800':complete?'#2196f3':'#4caf50'):'#ef5350'};display:inline-block;border-radius:1px;margin-right:1px;box-sizing:border-box"></div>`
      ).join('');
      const empty = Math.max(0, max - attempts.length);
      const emptySegs = Array(empty).fill(
        `<div style="width:${segW}%;height:100%;background:#1e1e40;display:inline-block;border-radius:1px;margin-right:1px;box-sizing:border-box"></div>`
      ).join('');
      return `<div class="plat-row">
        <div class="plat-ico"><img src="${cfg[0]}" width="14" height="14" style="border-radius:3px;display:block"></div>
        <div class="plat-name">${cfg[2]}</div>
        <div class="bar-track" style="background:transparent;display:flex;align-items:center;border:${trackBorder};border-radius:3px">${segs}${emptySegs}</div>
        <div class="bar-n">${used}/${max}</div>
      </div>`;
    }).join('');

    const nextRun = w.nextRunAt > 0
      ? '⏰ Next: ' + relTime(w.nextRunAt)
      : '';
    const errLine = w.lastError
      ? `<div class="mrow"><span class="mi">⚠️</span><span class="err">${esc(w.lastError.substring(0,60))}</span></div>`
      : '';

    const isRunning = w.status === 'RUNNING' || w.status === 'STOPPING';
    const cardCls = (isRunning ? 'running' : w.status === 'ERROR' ? 'error' : '')
                  + (w.disabled ? ' disabled-card' : '');
    const runDis   = isRunning ? 'disabled' : '';
    const stopCls  = isRunning ? 'btn btn-stop btn-stop-active' : 'btn btn-stop';

    return `<div class="worker-card ${cardCls}">
      <div class="wh">
        <div class="thread-icon">${THREAD_ICONS[idx % THREAD_ICONS.length]}</div>
        <div>
          <div class="thread-title">${w.name || 'Thread '+(idx+1)}</div>
        </div>
        <div class="badge ${w.status}">${w.status}</div>
        <label class="toggle" title="${w.disabled ? 'Enable thread' : 'Disable thread'}">
          <input type="checkbox" ${w.disabled ? '' : 'checked'} onchange="toggleWorker('${w.id}', this.checked)">
          <span class="toggle-slider"></span>
        </label>
      </div>

      <div class="plat-section">${bars}</div>

      <div class="wmeta">
        <div class="mrow"><span class="mi">⬆</span> Today: <b>${w.uploadsToday || 0}</b> &nbsp;·&nbsp; Session: <b>${w.uploads}</b></div>
        <div class="mrow"><span class="mi">🕒</span> Last run: ${w.lastRunAt || 'never'}</div>
        ${nextRun ? `<div class="mrow next-run">${nextRun}</div>` : ''}
        ${errLine}
      </div>

      <div class="wbtns">
        <button class="btn btn-run"   onclick="runWorker('${w.id}')"   ${runDis}>▶ Run</button>
        <button class="btn btn-force" onclick="forceWorker('${w.id}')" ${runDis}>⚡ Force</button>
        <button class="${stopCls}"    onclick="stopWorker('${w.id}')">⏹ Stop</button>
      </div>
    </div>`;
  }).join('');
}

function updateWorkerLog(id, text, cls) {
  if (!workerLogs[id]) workerLogs[id] = [];
  workerLogs[id].push({text, cls: cls||''});
  if (workerLogs[id].length > 100) workerLogs[id].shift();
  if (id === activeLogTab) renderLogPane();
}

function buildLogSection(workers) {
  const section = document.getElementById('log-section');
  const tabBar  = document.getElementById('log-tab-bar');
  if (!workers || !workers.length) { section.style.display = 'none'; return; }
  section.style.display = '';
  const ids = workers.map(w => w.id).join(',');
  if (tabBar.dataset.ids !== ids) {
    tabBar.dataset.ids = ids;
    if (!activeLogTab || !workers.find(w => w.id === activeLogTab))
      activeLogTab = workers[0].id;
    tabBar.innerHTML = workers.map((w, i) =>
      `<div class="log-tab${activeLogTab === w.id ? ' active' : ''}" onclick="switchLogTab('${w.id}')" data-wid="${w.id}">${THREAD_ICONS[i % THREAD_ICONS.length]} ${w.name || 'Thread '+(i+1)}</div>`
    ).join('');
  }
  renderLogPane();
}

async function switchLogTab(id) {
  activeLogTab = id;
  document.querySelectorAll('.log-tab').forEach(t => t.classList.toggle('active', t.dataset.wid === id));
  const events = await api('/api/worker/' + id + '/recent');
  if (events) recentEventsCache[id] = events;
  renderLogPane();
}

function renderLogPane() {
  const pane = document.getElementById('log-pane');
  if (!pane || !activeLogTab) return;

  const actions = workerLogs[activeLogTab] || [];
  const recent  = recentEventsCache[activeLogTab] || [];

  // Budget summary header — read from last cached workers response
  const cachedWorkers = window._lastWorkers || [];
  const worker  = cachedWorkers.find(w => w.id === activeLogTab);
  const budget  = worker ? (worker.budget || {}) : {};
  const budgetParts = Object.entries(budget)
    .filter(([,b]) => b.max > 0)
    .map(([p, b]) => {
      const c = b.used > b.max ? '#ffc107' : b.used >= b.max ? '#2196f3' : b.used > 0 ? '#e94560' : '#444';
      return `<span style="color:${c}">${p} ${b.used}/${b.max}</span>`;
    });
  const budgetLine = budgetParts.length
    ? `<div style="color:#555;padding-bottom:5px;margin-bottom:5px;border-bottom:1px solid #1a1a30">📊 ${budgetParts.join(' &nbsp;·&nbsp; ')}</div>`
    : '';

  // Recent events: API returns DESC (newest first) — reverse to ASC for terminal view
  const recentHtml = [...recent].reverse().map(r => {
    const t   = r.at ? new Date(r.at).toLocaleTimeString('en-GB',{hour:'2-digit',minute:'2-digit',second:'2-digit'}) : '';
    const wid = activeLogTab;
    if (r.type === 'upload') {
      let lines = `<div class="lok">[${t}] [${wid}][OK] ${esc(r.platform)} → <a class="log-link" href="${r.url}" target="_blank">${esc(r.url)}</a></div>`;
      if (r.title)     lines += `<div style="color:#3a5a3a">[${t}]  Title: ${esc(r.title)}</div>`;
      if (r.videoFile) lines += `<div style="color:#333">[${t}]  File: ${esc(r.videoFile)}</div>`;
      return lines;
    } else if (r.type === 'failure') {
      let lines = `<div class="lerr">[${t}] [${wid}][FAIL] ${esc(r.platform)}/${esc(r.videoFile||'')} : ${esc(r.error||'')}</div>`;
      if (r.title) lines += `<div style="color:#4a2a2a">[${t}]  Title: ${esc(r.title)}</div>`;
      return lines;
    } else if (r.type === 'ratelimit') {
      const reset = (r.resetAt || r.coolUntil || '').substring(0, 19).replace('T', ' ');
      return `<div class="lwrn">[${t}] [${wid}][RATE-LIMIT] ${esc(r.platform)} — reset ${reset}</div>`;
    } else if (r.type === 'event') {
      const sub  = r.subtype || '';
      const cls  = sub === 'ok' ? 'lok' : sub === 'fail' ? 'lerr' : sub === 'skip' ? 'lwrn' : '';
      const pfx  = sub === 'ok' ? '[OK]' : sub === 'fail' ? '[FAIL]' : sub === 'skip' ? '[SKIP]' : '[RUN]';
      const plat = r.platform ? `[${r.platform}] ` : '';
      return `<div class="${cls}" style="${cls?'':'color:#666'}">[${t}] ${pfx} ${plat}${esc(r.message)}</div>`;
    }
    return '';
  }).join('');

  // Action logs (session button clicks) go at the bottom — always newest
  const actionHtml = actions.map(l => `<div class="${l.cls}">${esc(l.text)}</div>`).join('');

  const divider1 = recentHtml && actionHtml
    ? '<div style="border-top:1px solid #1e1e3a;margin:5px 0;opacity:.5"></div>' : '';

  pane.innerHTML = (budgetLine || recentHtml || actionHtml)
    ? budgetLine + recentHtml + divider1 + actionHtml
    : '<span style="color:#333">No activity yet — click Run to start</span>';

  pane.scrollTop = pane.scrollHeight;
}

// Track previous worker states for log updates
const prevStatus = {};
async function pollWorkerStatus() {
  const ws = await api('/api/workers');
  if (!ws) return;
  ws.forEach(w => {
    const prev = prevStatus[w.id];
    if (prev && prev !== w.status) {
      const ts = new Date().toLocaleTimeString('en-GB', {hour:'2-digit',minute:'2-digit',second:'2-digit'});
      if (w.status === 'RUNNING')
        updateWorkerLog(w.id, `[${ts}] Run started`, 'lok');
      else if (w.status === 'IDLE' && prev === 'RUNNING')
        updateWorkerLog(w.id, `[${ts}] Run complete · +${w.uploads} uploads`, 'lok');
      else if (w.status === 'ERROR')
        updateWorkerLog(w.id, `[${ts}] ERROR: ${w.lastError}`, 'lerr');
      else if (w.status === 'STOPPING')
        updateWorkerLog(w.id, `[${ts}] Stopping…`, 'lwrn');
    }
    prevStatus[w.id] = w.status;
  });
}

function ts() { return new Date().toLocaleTimeString('en-GB',{hour:'2-digit',minute:'2-digit',second:'2-digit'}); }
async function runWorker(id)   { switchTab('workers'); switchLogTab(id); updateWorkerLog(id,`[${ts()}] ▶ Run triggered`,'lok');          await api('/api/worker/'+id+'/run');   loadWorkers(); }
async function forceWorker(id) { switchTab('workers'); switchLogTab(id); updateWorkerLog(id,`[${ts()}] ⚡ Force run — budget bypassed`,'lwrn'); await api('/api/worker/'+id+'/force'); loadWorkers(); }
async function stopWorker(id)    { updateWorkerLog(id,`[${ts()}] ⏹ Stop requested`,'lwrn'); await api('/api/worker/'+id+'/stop');  loadWorkers(); }
async function disableWorker(id) { await api('/api/worker/'+id+'/disable'); updateWorkerLog(id,`[${ts()}] ⊘ Thread disabled — scheduler will skip until re-enabled`,'lwrn'); loadWorkers(); }
async function enableWorker(id)  { await api('/api/worker/'+id+'/enable');  updateWorkerLog(id,`[${ts()}] ✓ Thread enabled — will run on next scheduled interval`,'lok');  loadWorkers(); }
async function toggleWorker(id, enabled) { if (enabled) await enableWorker(id); else await disableWorker(id); }
async function runAll()          { switchTab('workers'); await api('/api/run/all'); loadWorkers(); }
async function stopAll()         { await api('/api/run/stop'); loadWorkers(); }

// ── Uploads ──────────────────────────────────────────────────────────
async function loadUploads() {
  const data = await api('/api/uploads');
  if (!data) return;
  const NICHE_COLOR = {cricket:'#1e88e5', bhojpuri:'#e91e8c', cursed:'#7c4dff', comedy:'#f57c00'};
  document.getElementById('uploads-body').innerHTML = data.flatMap(g => [
    `<tr><td colspan="6" class="date-hdr">📅 ${g.date}</td></tr>`,
    ...(g.uploads||[]).map(u => {
      const cfg      = PLAT[u.platform];
      const srcThumb = u.thumbnailUrl || uploadThumb(u.platform, u.url);
      const img = srcThumb
        ? `<a href="${u.url||u.videoUrl||'#'}" target="_blank"><img class="thumb" src="${srcThumb}" loading="lazy"></a>`
        : `<a href="${u.url||'#'}" target="_blank"><div class="thumb-ph">${cfg ? `<img src="${cfg[0]}" width="28" height="28" style="border-radius:6px;opacity:.7">` : '?'}</div></a>`;
      const tags    = (u.hashtags||'').trim();
      const desc    = (u.description||'').trim();
      const srcHtml = u.source ? `<span class="src-badge src-${u.source}">${u.source}</span>` : '';
      const nicheCol = NICHE_COLOR[u.niche] || '#888';
      const workerHtml = u.workerName
        ? `<div style="font-size:.78rem;font-weight:600;color:#ccc">${esc(u.workerName)}</div>
           ${u.niche ? `<div style="font-size:.65rem;color:${nicheCol};text-transform:uppercase;letter-spacing:.04em">${esc(u.niche)}</div>` : ''}
           <div style="font-size:.62rem;color:#444">${esc(u.workerId||'')}</div>`
        : '';
      const shortFile = (u.videoFile||'').replace(/^.*[\\/]/, '').substring(0,30);
      return `<tr>
        <td style="padding:6px 10px">${img}</td>
        <td style="white-space:nowrap">${workerHtml}</td>
        <td>${platTag(u.platform)}${srcHtml}</td>
        <td>
          <div style="font-size:.82rem">${esc(u.title)}</div>
          ${desc ? `<div style="font-size:.68rem;color:#555;margin-top:2px">${esc(desc.substring(0,120))}${desc.length>120?'\u2026':''}</div>` : ''}
          ${tags ? `<div style="font-size:.65rem;color:#4caf50;margin-top:2px">${esc(tags)}</div>` : ''}
        </td>
        <td style="font-size:.62rem;color:#444;white-space:nowrap;max-width:120px;overflow:hidden;text-overflow:ellipsis" title="${esc(u.videoFile||'')}">${esc(shortFile)}</td>
        <td style="font-size:.7rem;color:#555;white-space:nowrap">${fmt(u.uploadedAt)}</td>
      </tr>`;
    })
  ]).join('');
}

// ── Pool ──────────────────────────────────────────────────────────────
async function loadPool() {
  const raw = await api('/api/downloads');
  if (!raw) return;
  // Sort latest downloaded first
  const data = raw.slice().sort((a, b) => {
    const da = (a.downloadedAt||'').substring(0,10), db = (b.downloadedAt||'').substring(0,10);
    if (db !== da) return db.localeCompare(da);
    return (b.views||0) - (a.views||0);
  });
  const onDisk  = data.filter(d => d.onDisk);
  const fresh   = onDisk.filter(d => !d.uploadedTo?.length);
  const partial = onDisk.filter(d => d.uploadedTo?.length > 0 && d.uploadedTo.length < 4);
  const done    = data.filter(d => d.uploadedTo?.length >= 4);
  const deleted = data.filter(d => !d.onDisk);
  set('pool-total',   data.length);
  set('pool-fresh',   fresh.length);
  set('pool-partial', partial.length);
  set('pool-done',    done.length);
  const fmtNum = n => n >= 1000000 ? (n/1000000).toFixed(1)+'M' : n >= 1000 ? (n/1000).toFixed(1)+'K' : (n||0).toString();
  document.getElementById('pool-body').innerHTML = data.map(d => {
    const gone = !d.onDisk;
    const rowStyle = gone ? 'opacity:.45' : '';
    const img = d.thumbnailUrl
      ? `<img class="thumb" src="${d.thumbnailUrl}" loading="lazy" style="${gone?'filter:grayscale(1)':''}">`
      : `<div class="thumb-ph">${srcIcon(d.source)}</div>`;
    const authorLabel = d.displayName ? `<span title="@${d.author||''}">${esc(d.displayName)}</span>` : (d.author ? `@${esc(d.author)}` : '—');
    const via = d.discoveredVia ? `<div style="font-size:.6rem;color:#6666aa;margin-top:2px" title="Found via: ${esc(d.discoveredVia)}">${esc(d.discoveredVia.substring(0,30))}</div>` : '';
    const diskBadge = gone ? `<span style="font-size:.6rem;background:#2a1a1a;color:#ef5350;border-radius:3px;padding:1px 4px;margin-left:4px">deleted</span>` : '';
    const sizeTxt = d.onDisk && d.fileSize > 0 ? (d.fileSize/1024/1024).toFixed(1)+' MB' : '—';
    return `<tr style="${rowStyle}">
      <td style="padding:6px 10px">${img}</td>
      <td><span style="font-size:.75rem">${srcIcon(d.source)} ${d.source}</span></td>
      <td style="font-size:.8rem;max-width:120px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${authorLabel}</td>
      <td style="max-width:220px" title="${esc(d.title)}">
        <div style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(d.title)}${diskBadge}</div>
        ${via}
      </td>
      <td>${d.duration > 0 ? d.duration+'s' : '—'}</td>
      <td style="font-weight:600;color:#64b5f6">${d.views > 0 ? fmtNum(d.views) : '—'}</td>
      <td style="color:#ef9a9a">${d.likes > 0 ? fmtNum(d.likes) : '—'}</td>
      <td style="font-size:.72rem;color:#666">${sizeTxt}</td>
      <td style="font-size:.68rem;color:#888;white-space:nowrap">${d.downloadedAt ? fmt(d.downloadedAt) : '—'}</td>
      <td>${(d.uploadedTo||[]).map(u=>platTag(u.platform)).join('')}</td>
    </tr>`;
  }).join('');
}

// ── History ───────────────────────────────────────────────────────────
async function loadHistory() {
  const data = await api('/api/history');
  if (!data) return;
  document.getElementById('hist-body').innerHTML = data.map(r => {
    const img = r.thumbnailUrl
      ? `<a href="${r.videoUrl||'#'}" target="_blank"><img class="thumb" src="${r.thumbnailUrl}" loading="lazy"></a>`
      : `<div class="thumb-ph" style="font-size:.6rem;color:#333">no thumb</div>`;
    const tags = (r.hashtags||'').trim();
    return `<tr>
      <td style="padding:6px 10px">${img}</td>
      <td style="padding:4px 6px">${srcIcon(r.source)}</td>
      <td>
        <div style="font-size:.82rem">${esc(r.title)}</div>
        <div style="font-size:.65rem;color:#444;margin-top:2px">${r.videoFile}</div>
      </td>
      <td style="font-size:.65rem;color:#4caf50">${esc(tags)}</td>
      <td>${(r.uploads||[]).map(u=>platTag(u.platform)).join('')}</td>
      <td style="font-size:.7rem;color:#555;white-space:nowrap">${fmt(r.uploads?.[0]?.uploadedAt)}</td>
    </tr>`;
  }).join('');
}

// ── Failures ──────────────────────────────────────────────────────────
let _failData = [];
async function loadFailures() {
  const data = await api('/api/failures');
  if (!data) return;
  _failData = data;

  // Populate worker filter
  const wSel = document.getElementById('fail-filter-worker');
  const pSel = document.getElementById('fail-filter-plat');
  const workers = [...new Set(data.map(f => f.workerId).filter(Boolean))].sort();
  const plats   = [...new Set(data.map(f => f.platform).filter(Boolean))].sort();
  const curW = wSel.value, curP = pSel.value;
  wSel.innerHTML = '<option value="">All workers</option>' + workers.map(w => `<option value="${w}" ${w===curW?'selected':''}>${w}</option>`).join('');
  pSel.innerHTML = '<option value="">All platforms</option>' + plats.map(p => `<option value="${p}" ${p===curP?'selected':''}>${p}</option>`).join('');

  renderFailures();
}

function renderFailures() {
  const wFilter = document.getElementById('fail-filter-worker').value;
  const pFilter = document.getElementById('fail-filter-plat').value;
  const rows = _failData.filter(f =>
    (!wFilter || f.workerId === wFilter) &&
    (!pFilter || f.platform === pFilter)
  );
  document.getElementById('fail-count').textContent = rows.length + ' failure' + (rows.length !== 1 ? 's' : '') + (_failData.length !== rows.length ? ' (filtered from ' + _failData.length + ')' : '');

  document.getElementById('fail-body').innerHTML = rows.map((f, i) => {
    const thumb = f.thumbnailUrl
      ? `<img src="${f.thumbnailUrl}" width="48" height="27" style="border-radius:3px;object-fit:cover;display:block" onerror="this.style.display='none'">`
      : `<div style="width:48px;height:27px;background:#222;border-radius:3px"></div>`;
    const shortErr = (f.error || '').length > 80 ? f.error.substring(0, 80) + '…' : (f.error || '');
    const hasLong  = (f.error || '').length > 80;
    const errHtml  = hasLong
      ? `<span class="err-short" id="es${i}" style="color:#ef5350;font-size:.72rem">${esc(shortErr)} <a href="#" onclick="this.closest('tr').querySelector('.err-full').style.display='';this.closest('tr').querySelector('.err-short').style.display='none';return false" style="color:#aaa;font-size:.68rem">[more]</a></span><span class="err-full" style="display:none;color:#ef5350;font-size:.72rem">${esc(f.error)}</span>`
      : `<span style="color:#ef5350;font-size:.72rem">${esc(f.error)}</span>`;
    const workerColor = ['#e94560','#2196f3','#ff9800','#9c27b0','#4caf50','#00bcd4'];
    const wIdx = ['worker1','worker2','worker3','worker4','worker5'].indexOf(f.workerId);
    const wColor = wIdx >= 0 ? workerColor[wIdx] : '#888';
    return `<tr class="fail-row">
      <td style="padding:4px">${thumb}</td>
      <td><span style="font-size:.7rem;color:${wColor};font-weight:600">${esc(f.workerName||f.workerId||'?')}</span></td>
      <td>${srcIcon(f.source)}</td>
      <td>${platTag(f.platform)}</td>
      <td>
        <div style="font-size:.75rem;color:#ccc;margin-bottom:3px">${esc(f.title||f.videoFile)}</div>
        ${errHtml}
      </td>
      <td style="font-size:.68rem;color:#555;white-space:nowrap">${fmt(f.failedAt)}</td>
    </tr>`;
  }).join('');
}

// ── Helpers ───────────────────────────────────────────────────────────
function set(id, v) { const el=document.getElementById(id); if(el) el.textContent=v; }
function esc(s) { return (s||'').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;'); }
function fmt(iso) { return (iso||'').substring(0,16).replace('T',' '); }
function relTime(ms) {
  const diff = Math.round((ms - Date.now()) / 60000);
  if (diff <= 0) return 'soon';
  if (diff < 60) return diff + 'm';
  return Math.floor(diff/60) + 'h ' + (diff%60) + 'm';
}
function platTag(p) {
  const cfg  = PLAT[p];
  const icon = cfg ? `<img src="${cfg[0]}" width="12" height="12" style="border-radius:2px;vertical-align:middle">` : '?';
  return `<span class="plat-tag">${icon} ${cfg ? cfg[2] : p}</span>`;
}
function uploadThumb(platform, url) {
  if (!url) return null;
  if (platform && platform.startsWith('youtube')) {
    const m = url.match(/(?:youtu\\.be\\/|[?&]v=)([\\w-]{11})/);
    if (m) return 'https://img.youtube.com/vi/' + m[1] + '/mqdefault.jpg';
  }
  if (platform === 'dailymotion') {
    const m = url.match(/dailymotion\\.com\\/video\\/([\\w]+)/);
    if (m) return 'https://www.dailymotion.com/thumbnail/video/' + m[1];
  }
  return null;
}

function srcIcon(s) {
  const domains = {reddit:'reddit.com', dailymotion:'dailymotion.com', bluesky:'bsky.app', twitter:'x.com', tiktok:'tiktok.com'};
  const d = domains[s];
  return d ? `<img src="${FAVICON}${d}" width="14" height="14" style="border-radius:3px;vertical-align:middle">` : '📁';
}

// ── Inline SVG Charts (zero external deps) ────────────────────────────
const CHART_BG   = '#1a1a35';
const CHART_GRID = '#2d2d52';
const CHART_LBL  = '#9999bb';
const CHART_TTL  = '#d0d0f0';

function showChartTip(e, text) {
  let tip = document.getElementById('_chart_tip');
  if (!tip) {
    tip = document.createElement('div');
    tip.id = '_chart_tip';
    tip.style.cssText = 'position:fixed;background:#1a1a35;color:#d0d0f0;border:1px solid #4a4a7a;border-radius:5px;padding:4px 10px;font-size:.78rem;font-family:monospace;pointer-events:none;z-index:9999;box-shadow:0 2px 8px #0008;display:none';
    document.body.appendChild(tip);
    document.addEventListener('click', ev => { if (!ev.target.dataset.tip) tip.style.display='none'; });
  }
  tip.textContent = text;
  tip.style.display = 'block';
  tip.style.left = (e.clientX + 14) + 'px';
  tip.style.top  = (e.clientY - 32) + 'px';
  e.stopPropagation();
}

function chartWrap(title, svgBody, W, H) {
  return `<div style="background:${CHART_BG};border-radius:8px;padding:14px 16px;position:relative">
    <div style="font-size:.78rem;font-weight:700;color:${CHART_TTL};letter-spacing:.05em;margin-bottom:10px">${title}</div>
    <svg viewBox="0 0 ${W} ${H}" style="width:100%;height:auto;display:block;overflow:visible">${svgBody}</svg>
  </div>`;
}

function svgCumulativeViews(vids, color) {
  // Sort videos by upload date, build running total of views
  const sorted = vids.filter(v => v.at && (v.views||0) >= 0)
    .map(v => ({ day: v.at.substring(0,10), views: v.views||0 }))
    .sort((a,b) => a.day.localeCompare(b.day));
  if (sorted.length < 2) return '';
  // Accumulate per day
  const byDay = {};
  sorted.forEach(v => { byDay[v.day] = (byDay[v.day]||0) + v.views; });
  const days = Object.keys(byDay).sort();
  const cumVals = [];
  let running = 0;
  days.forEach(d => { running += byDay[d]; cumVals.push(running); });
  const maxV = Math.max(...cumVals, 1);
  const W=420, H=130, PL=56, PB=22, PT=8, PR=8;
  const cW=W-PL-PR, cH=H-PB-PT;
  const n = days.length;
  const cx = i => (PL + Math.round(i/(n-1)*cW));
  const cy = v => (PT + Math.round((1-v/maxV)*cH));
  const linePts = cumVals.map((_,i)=>`${cx(i)},${cy(cumVals[i])}`).join(' ');
  const areaPts = `${cx(0)},${PT+cH} `+cumVals.map((_,i)=>`${cx(i)},${cy(cumVals[i])}`).join(' ')+` ${cx(n-1)},${PT+cH}`;
  const yTicks = [0,.5,1].map(f => {
    const y = (PT + cH*(1-f)).toFixed(1);
    return `<line x1="${PL}" y1="${y}" x2="${W-PR}" y2="${y}" stroke="${CHART_GRID}" stroke-width="1"/>
            <text x="${PL-5}" y="${+y+4}" text-anchor="end" font-size="10" fill="${CHART_LBL}" font-family="monospace">${fmtNum(Math.round(maxV*f))}</text>`;
  }).join('');
  const skip = Math.max(1, Math.floor(n/5));
  const xLabels = days.filter((_,i)=>i%skip===0||i===n-1).map((d,_,__,i=days.indexOf(d))=>
    `<text x="${cx(i)}" y="${H-4}" text-anchor="middle" font-size="10" fill="${CHART_LBL}">${d.substring(5)}</text>`
  ).join('');
  // Clickable dots at each data point
  const clickDots = cumVals.map((_,i)=>
    `<circle cx="${cx(i)}" cy="${cy(cumVals[i])}" r="5" fill="${color}" stroke="${CHART_BG}" stroke-width="1.5" style="cursor:pointer" data-tip="1" onclick="showChartTip(event,'${days[i]}: ${fmtNum(cumVals[i])} cumulative views')"><title>${days[i]}: ${fmtNum(cumVals[i])}</title></circle>`
  ).join('');
  // Milestone dot at end
  const endDot = `<text x="${cx(n-1)+7}" y="${cy(maxV)+4}" font-size="10" fill="${color}" font-weight="700">${fmtNum(maxV)}</text>`;
  const body = yTicks
    + `<polygon points="${areaPts}" fill="${color}" opacity=".15"/>`
    + `<polyline points="${linePts}" fill="none" stroke="${color}" stroke-width="2.5" stroke-linejoin="round"/>`
    + clickDots + endDot + xLabels;
  return chartWrap('CUMULATIVE VIEWS', body, W, H);
}

function svgDateVsViews(vids, color) {
  const byDay = {};
  vids.forEach(v => {
    const day = (v.at || '').substring(0, 10);
    if (!day) return;
    byDay[day] = (byDay[day] || 0) + (v.views || 0);
  });
  const days = Object.keys(byDay).sort();
  if (days.length < 2) return '';
  const vals = days.map(d => byDay[d]);
  const maxV = Math.max(...vals, 1);
  const W=420, H=130, PL=52, PB=22, PT=8, PR=8;
  const cW=W-PL-PR, cH=H-PB-PT;
  const n = days.length;
  const cx = i => (PL + Math.round(i/(n-1)*cW));
  const cy = v => (PT + Math.round((1-v/maxV)*cH));
  const linePts = days.map((_,i)=>`${cx(i)},${cy(vals[i])}`).join(' ');
  const areaPts = `${cx(0)},${PT+cH} `+days.map((_,i)=>`${cx(i)},${cy(vals[i])}`).join(' ')+` ${cx(n-1)},${PT+cH}`;
  const yTicks = [0,.5,1].map(f => {
    const y = (PT + cH*(1-f)).toFixed(1);
    return `<line x1="${PL}" y1="${y}" x2="${W-PR}" y2="${y}" stroke="${CHART_GRID}" stroke-width="1"/>
            <text x="${PL-5}" y="${+y+4}" text-anchor="end" font-size="10" fill="${CHART_LBL}" font-family="monospace">${fmtNum(Math.round(maxV*f))}</text>`;
  }).join('');
  const skip = Math.max(1, Math.floor(n/5));
  const xLabels = days.filter((_,i)=>i%skip===0||i===n-1).map((d,_,__,i=days.indexOf(d))=>
    `<text x="${cx(i)}" y="${H-4}" text-anchor="middle" font-size="10" fill="${CHART_LBL}">${d.substring(5)}</text>`
  ).join('');
  const dots = days.map((d,i)=>
    `<circle cx="${cx(i)}" cy="${cy(vals[i])}" r="5" fill="${color}" stroke="${CHART_BG}" stroke-width="1.5" style="cursor:pointer" data-tip="1" onclick="showChartTip(event,'${d}: ${fmtNum(vals[i])} views')"><title>${d}: ${fmtNum(vals[i])}</title></circle>`
  ).join('');
  const body = yTicks
    + `<polygon points="${areaPts}" fill="${color}" opacity=".18"/>`
    + `<polyline points="${linePts}" fill="none" stroke="${color}" stroke-width="2.5" stroke-linejoin="round"/>`
    + dots + xLabels;
  return chartWrap('VIEWS TREND (DATE)', body, W, H);
}

""";
    }

    private static String dashHtml1b() {
        return """

// ── Additional SVG Charts ─────────────────────────────────────────────

// Subscriber progress gauge (SVG arc)
function svgSubGauge(current, goal, color) {
  const pct = Math.min(1, current / goal);
  const W = 200, H = 120;
  const cx = W/2, cy = 105, r = 80;
  // Arc from 180deg to 0deg (bottom half circle)
  const startAngle = Math.PI, endAngle = 0;
  const sweepAngle = Math.PI * pct;
  const x1 = cx + r * Math.cos(startAngle), y1 = cy + r * Math.sin(startAngle);
  const x2 = cx + r * Math.cos(startAngle + sweepAngle), y2 = cy + r * Math.sin(startAngle + sweepAngle);
  const largeArc = pct > 0.5 ? 1 : 0;
  const bgX2 = cx + r * Math.cos(endAngle), bgY2 = cy + r * Math.sin(endAngle);
  const body = `
    <path d="M ${x1} ${y1} A ${r} ${r} 0 1 1 ${bgX2} ${bgY2}" fill="none" stroke="#1e1e3a" stroke-width="14" stroke-linecap="round"/>
    ${pct > 0 ? `<path d="M ${x1} ${y1} A ${r} ${r} 0 ${largeArc} 1 ${x2} ${y2}" fill="none" stroke="${color}" stroke-width="14" stroke-linecap="round"/>` : ''}
    <text x="${cx}" y="${cy - 22}" text-anchor="middle" font-size="26" font-weight="800" fill="${pct >= 1 ? '#4caf50' : color}" font-family="monospace">${fmtNum(current)}</text>
    <text x="${cx}" y="${cy - 6}" text-anchor="middle" font-size="11" fill="#888" font-family="monospace">/ ${fmtNum(goal)} subs</text>
    <text x="${cx}" y="${cy + 10}" text-anchor="middle" font-size="11" fill="${pct >= 1 ? '#4caf50' : '#aaa'}" font-family="monospace">${Math.round(pct * 100)}% to YPP</text>
  `;
  return chartWrap('SUBSCRIBERS — YPP GOAL', body, W, H);
}

// Horizontal bar chart: top N videos by views
function svgTopVideos(vids, color, topN = 8) {
  const top = [...vids].sort((a,b)=>(b.views||0)-(a.views||0)).slice(0, topN);
  if (!top.length) return '';
  const maxV = Math.max(1, top[0].views || 0);
  const rowH = 18, pad = 6, labelW = 120, W = 420, H = top.length * rowH + pad * 2;
  const barW = W - labelW - 55;
  const rows = top.map((v, i) => {
    const bw = Math.max(2, Math.round((v.views||0) / maxV * barW));
    const y = pad + i * rowH;
    const label = (v.title || v.id || '').substring(0, 16);
    const badge = v.isShort
      ? `<text x="${labelW - 2}" y="${y + 12}" text-anchor="end" font-size="7" fill="#ff6d00" font-family="monospace">S</text>`
      : `<text x="${labelW - 2}" y="${y + 12}" text-anchor="end" font-size="7" fill="#555" font-family="monospace">V</text>`;
    return `
      <text x="${labelW - 7}" y="${y + 12}" text-anchor="end" font-size="9" fill="${CHART_LBL}" font-family="monospace">${esc(label)}</text>
      ${badge}
      <rect x="${labelW}" y="${y + 2}" width="${bw}" height="13" rx="2" fill="${color}" opacity="${i === 0 ? 1 : Math.max(0.35, 0.9 - i * 0.06)}"/>
      <text x="${labelW + bw + 4}" y="${y + 12}" font-size="9" fill="${color}" font-family="monospace" font-weight="700">${fmtNum(v.views||0)}</text>
    `;
  }).join('');
  const body = rows;
  return chartWrap(`TOP ${top.length} VIDEOS BY VIEWS`, body, W, H);
}

// Shorts vs Videos comparison (2 grouped bars)
function svgShortsVsVideos(vids, color) {
  const shorts = vids.filter(v => v.isShort === true);
  const videos = vids.filter(v => v.isShort === false);
  if (!shorts.length && !videos.length) return '';
  const avgS = shorts.length ? Math.round(shorts.reduce((s,v)=>s+(v.views||0),0)/shorts.length) : 0;
  const avgV = videos.length ? Math.round(videos.reduce((s,v)=>s+(v.views||0),0)/videos.length) : 0;
  const totS = shorts.reduce((s,v)=>s+(v.views||0),0);
  const totV = videos.reduce((s,v)=>s+(v.views||0),0);
  const maxAvg = Math.max(avgS, avgV, 1);
  const W = 420, H = 130, PL = 10, PB = 40, PT = 12, PR = 10;
  const cW = W - PL - PR, cH = H - PB - PT;
  const bW = Math.round(cW * 0.28), gap = Math.round(cW * 0.14);
  const cx1 = PL + Math.round(cW * 0.22), cx2 = PL + Math.round(cW * 0.62);
  const h1 = Math.round(avgS / maxAvg * cH), h2 = Math.round(avgV / maxAvg * cH);
  const y1 = PT + cH - h1, y2 = PT + cH - h2;
  const baseY = PT + cH;
  const body = `
    <line x1="${PL}" y1="${PT}" x2="${PL}" y2="${baseY}" stroke="${CHART_GRID}" stroke-width="1"/>
    <line x1="${PL}" y1="${baseY}" x2="${W - PR}" y2="${baseY}" stroke="${CHART_GRID}" stroke-width="1"/>
    ${h1 > 0 ? `<rect x="${cx1 - bW/2}" y="${y1}" width="${bW}" height="${h1}" rx="4" fill="${color}" opacity=".9"/>` : ''}
    ${h2 > 0 ? `<rect x="${cx2 - bW/2}" y="${y2}" width="${bW}" height="${h2}" rx="4" fill="${color}" opacity=".5"/>` : ''}
    <text x="${cx1}" y="${y1 - 5}" text-anchor="middle" font-size="11" fill="${color}" font-weight="700" font-family="monospace">${fmtNum(avgS)}</text>
    <text x="${cx2}" y="${y2 - 5}" text-anchor="middle" font-size="11" fill="${color}" font-weight="700" font-family="monospace">${fmtNum(avgV)}</text>
    <text x="${cx1}" y="${baseY + 14}" text-anchor="middle" font-size="11" fill="${CHART_LBL}" font-family="monospace">Shorts (${shorts.length})</text>
    <text x="${cx2}" y="${baseY + 14}" text-anchor="middle" font-size="11" fill="${CHART_LBL}" font-family="monospace">Videos (${videos.length})</text>
    <text x="${cx1}" y="${baseY + 26}" text-anchor="middle" font-size="10" fill="#888" font-family="monospace">${fmtNum(totS)} total</text>
    <text x="${cx2}" y="${baseY + 26}" text-anchor="middle" font-size="10" fill="#888" font-family="monospace">${fmtNum(totV)} total</text>
    <text x="${W/2}" y="${baseY + 38}" text-anchor="middle" font-size="9" fill="#666" font-family="monospace">avg views per video</text>
  `;
  return chartWrap('SHORTS vs VIDEOS', body, W, H);
}

// ── Platform Stats ────────────────────────────────────────────────────
const WORKER_COLORS = ['#e94560','#2196f3','#ff9800','#9c27b0','#4caf50','#00bcd4'];
const DAYS_SHORT = ['7d','6d','5d','4d','3d','2d','1d'];

async function loadPlatformStats() {
  const data = await api('/api/platform-stats');
  if (!data) return;
  const grid = document.getElementById('plat-stats-grid');

  grid.innerHTML = Object.entries(data).map(([plat, ps]) => {
    const cfg = PLAT[plat];
    if (!ps.totalAll && !ps.totalToday) return ''; // skip empty platforms

    const workers = ps.workers || [];
    const maxTotal = Math.max(1, ...workers.map(w => w.total));
    const maxDay   = Math.max(1, ...workers.flatMap(w => w.last7));

    // Worker contribution bars
    const workerBars = workers.map((w, i) => {
      const pct = Math.round(w.total / maxTotal * 100);
      const col = WORKER_COLORS[i % WORKER_COLORS.length];
      const lastAgo = w.lastUpload ? relTimeAgo(w.lastUpload) : '—';
      return `<div class="ps-wrow">
        <div class="ps-wdot" style="background:${col}"></div>
        <div class="ps-wname">${esc(w.name)}</div>
        <div class="ps-wbar-track">
          <div class="ps-wbar-fill" style="width:${pct}%;background:${col}"></div>
        </div>
        <div class="ps-wcount">${w.total}</div>
        ${w.today > 0 ? `<span class="ps-today-badge">+${w.today}</span>` : ''}
      </div>`;
    }).join('');

    // 7-day sparkbar
    const allDayTotals = Array(7).fill(0);
    workers.forEach(w => { w.last7.forEach((v, i) => { allDayTotals[i] += v; }); });
    const maxBar = Math.max(1, ...allDayTotals);
    const sparkBars = allDayTotals.map((v, i) => {
      const h = Math.max(2, Math.round(v / maxBar * 28));
      const isToday = i === 6;
      const col = isToday ? '#e94560' : '#2a2a5a';
      return `<div class="ps-day" style="height:${h}px;background:${col}" title="${DAYS_SHORT[i]}: ${v}"></div>`;
    }).join('');

    const successRate = ps.totalAll > 0
      ? Math.round((ps.totalAll / (ps.totalAll + ps.totalFailed)) * 100)
      : 100;

    return `<div class="ps-card">
      <div class="ps-header">
        <div class="ps-icon"><img src="${cfg ? cfg[0] : ''}" width="20" height="20" style="border-radius:5px"></div>
        <div class="ps-title">${cfg ? cfg[2] : plat}</div>
        <div class="ps-totals">
          <div class="ps-num"><span class="ps-big">${ps.totalAll}</span><span class="ps-sub">all‑time</span></div>
          <div class="ps-num"><span class="ps-big" style="color:#4caf50">${ps.totalToday}</span><span class="ps-sub">today</span></div>
        </div>
      </div>
      <div class="ps-worker-row">${workerBars}</div>
      <div>
        <div class="ps-history">${sparkBars}</div>
        <div class="ps-history-label"><span>7 days ago</span><span>today</span></div>
      </div>
      <div style="display:flex;gap:6px;align-items:center">
        ${ps.totalFailed > 0 ? `<span class="ps-fail-badge">✗ ${ps.totalFailed} failed</span>` : ''}
        <span style="font-size:.65rem;color:#444;margin-left:auto">✓ ${successRate}% success rate</span>
      </div>
    </div>`;
  }).join('');
}

function relTimeAgo(iso) {
  if (!iso) return '—';
  const diff = Math.round((Date.now() - new Date(iso).getTime()) / 60000);
  if (diff < 1)  return 'just now';
  if (diff < 60) return diff + 'm ago';
  if (diff < 1440) return Math.floor(diff/60) + 'h ago';
  return Math.floor(diff/1440) + 'd ago';
}

// ── Analytics ─────────────────────────────────────────────────────────
function fmtNum(n) {
  if (!n || n === 0) return '0';
  if (n >= 1000000) return (n/1000000).toFixed(1) + 'M';
  if (n >= 1000)    return (n/1000).toFixed(1) + 'K';
  return String(n);
}
""";
    }

    private static String dashHtml2() {
        return """

let _anaData     = null;
let _anaTab      = 'yt';
let _anaFetchedAt = null;
let _anaPlatform  = 'yt';

function loadAnalytics() {
  if (_anaData) { renderAnaTab(_anaTab); return; }
  fetchAnalytics();
}

async function fetchAnalytics() {
  const container = document.getElementById('ana-content');
  container.innerHTML = '<div class="live-empty" style="color:#888">Fetching from platform APIs\u2026 check the Logs tab for progress.</div>';
  await api('/api/performance');
  let attempts = 0;
  const poll = async () => {
    const d = await api('/api/performance');
    if (!d) { container.innerHTML = '<div class="live-empty" style="color:#ef5350">Failed to reach server.</div>'; return; }
    if (d.loading) {
      attempts++;
      if (attempts > 45) {
        container.innerHTML = '<div class="live-empty" style="color:#ff9800">Analytics fetch is taking very long. Try clicking Refresh in the Analytics tab overview once data loads, or check Logs for errors.</div>';
        return;
      }
      setTimeout(poll, 2000); return;
    }
    _anaData = d; _anaFetchedAt = new Date(); renderAnaTab(_anaTab);
  };
  poll();
}

function refreshAnalytics() {
  _anaData = null; _anaFetchedAt = null;
  const container = document.getElementById('ana-content');
  container.innerHTML = '<div class="live-empty" style="color:#888">Refreshing\u2026 check the Logs tab for progress.</div>';
  api('/api/performance/refresh').then(() => {
    const poll = async () => {
      const d = await api('/api/performance');
      if (!d || d.loading) { setTimeout(poll, 2000); return; }
      _anaData = d; _anaFetchedAt = new Date(); renderAnaTab(_anaTab);
    };
    poll();
  });
}

function switchAnaTab(name) {
  _anaTab = name;
  document.querySelectorAll('.ana-inner-tab').forEach(t => t.classList.toggle('active', t.dataset.at === name));
  document.querySelectorAll('.ana-inner-panel').forEach(p => p.style.display = p.dataset.ap === name ? '' : 'none');
}

function renderAnaTab(activeTab) {
  const data = _anaData;
  const container = document.getElementById('ana-content');
  try {

  const ytWorkers = data.youtube     || [];
  const fbWorkers = data.facebook    || [];
  const igWorkers = data.instagram   || [];
  const dmWorkers = data.dailymotion || [];
  const ytVids = ytWorkers.flatMap(w => w.videos || []);
  const fbVids = fbWorkers.flatMap(w => w.videos || []);
  const dmVids = dmWorkers.flatMap(w => w.videos || []);

  const hasAnyData = ytVids.length||fbVids.length||dmVids.length
    ||ytWorkers.some(w=>(w.subscriberCount??-1)>=0)
    ||fbWorkers.some(w=>(w.fanCount??-1)>=0)
    ||igWorkers.some(w=>(w.followerCount??-1)>=0)
    ||dmWorkers.some(w=>(w.followerCount??-1)>=0);

  if (!hasAnyData) {
    container.innerHTML = '<div class="live-empty">No analytics data yet \u2014 check the Logs tab.</div>';
    return;
  }

  // Pick a valid default platform
  const validPlats = [
    ytVids.length||ytWorkers.some(w=>(w.subscriberCount??-1)>=0) ? 'yt':null,
    fbVids.length||fbWorkers.some(w=>(w.fanCount??-1)>=0)        ? 'fb':null,
    igWorkers.some(w=>(w.followerCount??-1)>=0)                  ? 'ig':null,
    dmVids.length||dmWorkers.some(w=>(w.followerCount??-1)>=0)   ? 'dm':null,
  ].filter(Boolean);
  if (!validPlats.includes(_anaPlatform)) _anaPlatform = validPlats[0]||'yt';

  const GOALS   = {yt:1000,   fb:10000, ig:10000, dm:1000};
  const GOAL_LBL= {yt:'Monetisation', fb:'In-stream Ads', ig:'Creator Milestone', dm:'Monetisation'};

  const fetchedStr = _anaFetchedAt
    ? _anaFetchedAt.toLocaleTimeString('en-GB',{hour:'2-digit',minute:'2-digit'})
    : '';

  // Platform tiles
  function platTile(plat, icon, name, color, workers, videos) {
    const followKey  = {yt:'subscriberCount',fb:'fanCount',ig:'followerCount',dm:'followerCount'}[plat];
    const followLabel= {yt:'subscribers',fb:'fans',ig:'followers',dm:'followers'}[plat];
    const hasVids    = videos.length > 0;
    const hasFollow  = workers.some(w=>(w[followKey]??-1)>=0);
    if (!hasVids && !hasFollow) return '';

    const isActive     = plat === _anaPlatform;
    const goal         = GOALS[plat];
    const totViews     = workers.reduce((s,w)=>s+(w.totalViews||0),0);
    const totLikes     = workers.reduce((s,w)=>s+(w.totalLikes||0),0);
    const totComs      = workers.reduce((s,w)=>s+(w.totalComments||0),0);
    const avgViews     = hasVids ? Math.round(totViews/Math.max(1,videos.length)) : 0;
    const engRate      = totViews>0 ? ((totLikes+totComs)/totViews*100).toFixed(1) : null;
    const totFollowers = workers.reduce((s,w)=>{const v=w[followKey]??-1;return v>=0?s+v:s},0);
    const goalPct      = hasFollow ? Math.min(100,Math.round(totFollowers/goal*100)) : null;
    const tc = isActive ? color : '#666';

    return `<div class="ana-plat-tile${isActive?' ana-plat-active':''}" data-plat="${plat}"
        onclick="switchAnaPlatform('${plat}')"
        style="border-top:3px solid ${isActive?color:'#1e1e3a'}">
      <div style="display:flex;align-items:center;gap:7px;margin-bottom:8px">
        <img src="${FAVICON}${icon}" width="15" height="15" style="border-radius:3px">
        <span style="font-size:.85rem;font-weight:700;color:${tc}">${name}</span>
        ${isActive?`<span style="font-size:.72rem;color:${color};margin-left:auto">\u25bc</span>`:''}
      </div>
      ${hasVids?`
      <div style="font-size:2rem;font-weight:800;color:${isActive?color:'#bbb'};line-height:1;margin-bottom:2px">${fmtNum(totViews)}</div>
      <div style="font-size:.72rem;color:#888;margin-bottom:8px;text-transform:uppercase;letter-spacing:.04em">total views</div>`:
      `<div style="font-size:.78rem;color:#888;margin-bottom:10px">follower growth only</div>`}
      ${goalPct!==null?`
      <div style="background:#12122a;border-radius:4px;height:6px;overflow:hidden;margin-bottom:4px">
        <div style="height:100%;width:${goalPct}%;background:${goalPct>=100?'#4caf50':color};border-radius:4px"></div>
      </div>
      <div style="display:flex;justify-content:space-between;font-size:.7rem;color:#777;margin-bottom:8px">
        <span style="color:${isActive?(goalPct>=100?'#4caf50':color):'#888'}">${fmtNum(totFollowers)} ${followLabel}</span>
        <span>${goalPct}% of ${fmtNum(goal)}</span>
      </div>`:''}
      ${hasVids&&engRate?`
      <div style="display:flex;border-top:1px solid #1a1a38;padding-top:8px">
        <div style="flex:1;text-align:center">
          <div style="font-size:.88rem;font-weight:700;color:${tc}">${fmtNum(totLikes)}</div>
          <div style="font-size:.68rem;color:#888">likes</div>
        </div>
        <div style="flex:1;text-align:center;border-left:1px solid #1a1a38">
          <div style="font-size:.88rem;font-weight:700;color:${tc}">${fmtNum(avgViews)}</div>
          <div style="font-size:.68rem;color:#888">avg/vid</div>
        </div>
        <div style="flex:1;text-align:center;border-left:1px solid #1a1a38">
          <div style="font-size:.88rem;font-weight:700;color:${tc}">${engRate}%</div>
          <div style="font-size:.68rem;color:#888">eng</div>
        </div>
      </div>`:''}
    </div>`;
  }

  const tilesHtml = [
    platTile('yt','youtube.com',    'YouTube',    '#ff6d00', ytWorkers, ytVids),
    platTile('fb','facebook.com',   'Facebook',   '#1877f2', fbWorkers, fbVids),
    platTile('ig','instagram.com',  'Instagram',  '#e1306c', igWorkers, []),
    platTile('dm','dailymotion.com','Dailymotion','#0066dc', dmWorkers, dmVids),
  ].filter(Boolean).join('');

  const refreshBtn = `<div style="display:flex;justify-content:flex-end;margin-bottom:14px">
    <button onclick="refreshAnalytics()" style="background:#1a1a38;border:1px solid #2a2a50;color:#aaa;font-size:.78rem;padding:4px 12px;border-radius:4px;cursor:pointer">
      \u21bb Refresh${fetchedStr?' \u00b7 '+fetchedStr:''}
    </button>
  </div>`;

  container.innerHTML = refreshBtn
    + `<div style="display:flex;gap:10px;margin-bottom:0">${tilesHtml}</div>`
    + `<div id="ana-plat-detail" style="background:#0d0d22;border:1px solid #1e1e3a;border-top:none;border-radius:0 0 10px 10px;padding:20px">
        ${buildPlatDetail(_anaPlatform,data)}
       </div>`;

  } catch(err) {
    container.innerHTML = '<div class="live-empty" style="color:#ef5350">Render error: '+err.message+'</div>';
  }
}

function switchAnaPlatform(plat) {
  _anaPlatform = plat;
  renderAnaTab(_anaTab);
}

function buildPlatDetail(plat, data) {
  const PMETA = {
    yt:{workers:data.youtube||[],    color:'#ff6d00',icon:'youtube.com',    followKey:'subscriberCount',followLabel:'subscribers',goal:1000, goalLbl:'YouTube Monetisation'},
    fb:{workers:data.facebook||[],   color:'#1877f2',icon:'facebook.com',   followKey:'fanCount',       followLabel:'page fans',   goal:10000,goalLbl:'In-stream Ads'},
    ig:{workers:data.instagram||[],  color:'#e1306c',icon:'instagram.com',  followKey:'followerCount',  followLabel:'followers',   goal:10000,goalLbl:'Creator Milestone'},
    dm:{workers:data.dailymotion||[],color:'#0066dc',icon:'dailymotion.com',followKey:'followerCount',  followLabel:'followers',   goal:1000, goalLbl:'Dailymotion Monetisation'},
  };
  const {workers,color,icon,followKey,followLabel,goal,goalLbl} = PMETA[plat]||PMETA.yt;

  const totViews    = workers.reduce((s,w)=>s+(w.totalViews||0),0);
  const totLikes    = workers.reduce((s,w)=>s+(w.totalLikes||0),0);
  const totComs     = workers.reduce((s,w)=>s+(w.totalComments||0),0);
  const allVids     = workers.flatMap(w=>w.videos||[]);
  const avgViews    = allVids.length ? Math.round(totViews/allVids.length) : 0;
  const engRate     = totViews>0 ? ((totLikes+totComs)/totViews*100).toFixed(2)+'%' : '\u2014';
  const maxWV       = Math.max(1,...workers.map(w=>w.totalViews||0));
  const hasFollowers= workers.some(w=>(w[followKey]??-1)>=0);
  const hasVids     = allVids.length>0;

  // Goal progress section
  const goalRows = workers.map((w,wi) => {
    const fval = w[followKey] ?? -1;
    const col  = WORKER_COLORS[wi % WORKER_COLORS.length];
    if (fval < 0) return `<div class="ana-sub-row">
      <span class="ana-sub-name" style="color:${col}">${esc(w.username||w.workerName)}</span>
      <span style="font-size:.78rem;color:#888;margin-left:8px">count unavailable</span>
    </div>`;
    const pct  = Math.min(100,Math.round(fval/goal*100));
    const need = Math.max(0,goal-fval);
    const oldestTs = (w.videos||[]).filter(v=>v.at).map(v=>new Date(v.at).getTime()).sort((a,b)=>a-b)[0];
    const ageDays  = oldestTs ? Math.max(1,(Date.now()-oldestTs)/86400000) : null;
    const spd      = ageDays && fval>0 ? (fval/ageDays).toFixed(1) : null;
    const eta      = spd && need>0 ? Math.ceil(need/+spd) : null;
    const barCol   = pct>=100 ? '#4caf50' : col;
    const uname    = w.username ? `<span style="font-size:.75rem;color:#888;margin-left:6px">@${esc(w.username)}</span>` : '';
    return `<div class="ana-sub-row">
      <div style="display:flex;justify-content:space-between;align-items:baseline;margin-bottom:4px">
        <span><span class="ana-sub-name" style="color:${col}">${esc(w.workerName)}</span>${uname}</span>
        <span style="font-size:.9rem;font-weight:800;color:${pct>=100?'#4caf50':col}">${fmtNum(fval)}<span style="font-size:.75rem;color:#888;font-weight:400"> / ${fmtNum(goal)}</span></span>
      </div>
      <div style="background:#12122a;border-radius:6px;height:9px;overflow:hidden;margin-bottom:4px">
        <div style="height:100%;width:${pct}%;background:${barCol};border-radius:6px"></div>
      </div>
      <div style="display:flex;justify-content:space-between;font-size:.75rem;color:#888">
        <span>${pct}% \u2014 goal: ${fmtNum(goal)} ${followLabel} (${goalLbl})</span>
        <span>${eta?'~'+eta+'d at '+spd+'/day':pct>=100?'Goal reached!':need+' to go'}</span>
      </div>
    </div>`;
  }).join('');

  const goalSection = `<div style="background:#111122;border-radius:8px;padding:14px 18px;margin-bottom:20px">
    <div style="font-size:.8rem;font-weight:700;color:#999;letter-spacing:.06em;margin-bottom:12px">GOAL \u2014 ${fmtNum(goal)} ${followLabel.toUpperCase()} (${goalLbl.toUpperCase()})</div>
    ${goalRows||'<div style="color:#888;font-size:.8rem">No data</div>'}
  </div>`;

  if (!hasVids) return goalSection
    + `<div style="color:#888;font-size:.82rem;text-align:center;padding:20px 0">No video analytics for this platform</div>`;

  // Stats bar — add subscribers + video count for YouTube
  const totSubs = plat === 'yt' ? workers.reduce((s,w)=>{ const v=w.subscriberCount??-1; return v>=0?s+v:s; }, 0) : -1;
  const totVidCount = plat === 'yt' ? workers.reduce((s,w)=>s+(w.videoCount||0), 0) : 0;
  const statCells = [
    ...(totSubs >= 0 ? [{v:fmtNum(totSubs), l:'Subscribers', c:color}] : []),
    {v:fmtNum(totViews),   l:'Total Views',  c:color},
    {v:fmtNum(totLikes),   l:'Total Likes',  c:'#ccc'},
    {v:fmtNum(totComs),    l:'Comments',     c:'#aaa'},
    {v:fmtNum(avgViews),   l:'Avg/Video',    c:color},
    {v:engRate,            l:'Eng Rate',      c:'#ccc'},
    {v:String(allVids.length||(totVidCount||'')),l:'Videos',    c:'#aaa'},
  ];
  const statsHtml = `<div style="display:flex;flex-wrap:wrap;background:#111122;border-radius:8px;overflow:hidden;margin-bottom:20px">
    ${statCells.map((s,i)=>`<div style="flex:1;min-width:80px;padding:13px 15px${i<statCells.length-1?';border-right:1px solid #1a1a38':''}">
      <div style="font-size:1.05rem;font-weight:800;color:${s.c};line-height:1;margin-bottom:3px">${s.v}</div>
      <div style="font-size:.72rem;color:#888;text-transform:uppercase;letter-spacing:.05em">${s.l}</div>
    </div>`).join('')}
  </div>`;

  // Top 5 videos
  const top5 = [...allVids].sort((a,b)=>(b.views||0)-(a.views||0)).slice(0,5);
  const maxV = Math.max(1,...top5.map(v=>v.views||0));
  const top5html = top5.map((v,i) => {
    const pct = Math.round((v.views||0)/maxV*100);
    const thumb = v.thumb
      ? `<a href="${v.url||'#'}" target="_blank" style="flex-shrink:0"><img src="${v.thumb}" style="width:90px;height:51px;object-fit:cover;border-radius:5px;display:block"></a>`
      : `<a href="${v.url||'#'}" target="_blank" style="flex-shrink:0"><div style="width:90px;height:51px;background:#1a1a38;border-radius:5px;display:flex;align-items:center;justify-content:center"><img src="${FAVICON}${icon}" width="20" height="20" style="opacity:.3"></div></a>`;
    const dateStr = v.at ? v.at.substring(0,10) : '';
    const tags = Array.isArray(v.tags) ? v.tags.slice(0,6).map(t=>`<span style="background:#12122a;color:#888;border-radius:3px;padding:1px 5px;font-size:.68rem">#${esc(t.replace(/^#/,''))}</span>`).join('') : '';
    const SRC_ICON = {tiktok:'tiktok.com',dailymotion:'dailymotion.com',bluesky:'bsky.app',reddit:'reddit.com',instagram:'instagram.com'};
    const SRC_LBL  = {tiktok:'TikTok',dailymotion:'Dailymotion',bluesky:'Bluesky',reddit:'Reddit',instagram:'Instagram'};
    const srcKey   = v.source||'';
    const srcBadge = srcKey && srcKey !== 'unknown'
      ? SRC_ICON[srcKey]
        ? `<span style="display:inline-flex;align-items:center;gap:3px;background:#12122a;border-radius:3px;padding:1px 5px;font-size:.68rem;color:#aaa"><img src="${FAVICON}${SRC_ICON[srcKey]}" width="10" height="10" style="border-radius:2px">${SRC_LBL[srcKey]}</span>`
        : `<span style="background:#12122a;border-radius:3px;padding:1px 5px;font-size:.68rem;color:#888">${esc(srcKey)}</span>`
      : '';
    return `<div style="display:flex;gap:10px;align-items:flex-start;padding:10px 0;border-bottom:1px solid #0f0f20">
      <div style="font-size:.85rem;font-weight:800;color:#555;width:18px;flex-shrink:0;text-align:right;padding-top:6px">${i+1}</div>
      ${thumb}
      <div style="flex:1;min-width:0">
        <div style="font-size:.82rem;color:#eee;font-weight:600;overflow:hidden;white-space:nowrap;text-overflow:ellipsis;margin-bottom:4px" title="${esc(v.title||v.id)}">${esc((v.title||v.id||'').substring(0,60))}</div>
        <div style="display:flex;gap:8px;font-size:.75rem;margin-bottom:4px;align-items:center;flex-wrap:wrap">
          <span style="color:${color};font-weight:700">${fmtNum(v.views||0)} views</span>
          <span style="color:#aaa">${fmtNum(v.likes||0)} likes</span>
          ${(v.comments||0)>0?`<span style="color:#888">${fmtNum(v.comments)} cmts</span>`:''}
          ${srcBadge}
          ${dateStr?`<span style="color:#555;margin-left:auto">${dateStr}</span>`:''}
        </div>
        ${tags?`<div style="display:flex;flex-wrap:wrap;gap:3px;margin-bottom:4px">${tags}</div>`:''}
        <div style="background:#0a0a1a;border-radius:2px;height:3px;overflow:hidden">
          <div style="height:100%;width:${pct}%;background:${color}"></div>
        </div>
      </div>
    </div>`;
  }).join('');

  // Per-channel breakdown
  const channelRows = workers.map((w,wi) => {
    const col  = WORKER_COLORS[wi % WORKER_COLORS.length];
    const pct  = Math.round((w.totalViews||0)/maxWV*100);
    const fval = w[followKey]??-1;
    const badge= fval>=0
      ? `<span style="background:#1a1a38;border-radius:3px;padding:1px 5px;color:${col};font-size:.72rem">${fmtNum(fval)} ${followLabel}</span>`
      : '';
    return `<div style="margin-bottom:16px">
      <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;margin-bottom:6px">
        <span style="font-size:.82rem;font-weight:700;color:${col}">${esc(w.workerName)}</span>
        ${badge}
        <span style="margin-left:auto;font-size:.75rem;color:#aaa">${fmtNum(w.totalViews||0)} views</span>
      </div>
      <div style="background:#0a0a1a;border-radius:4px;height:8px;overflow:hidden;margin-bottom:4px">
        <div style="height:100%;width:${pct}%;background:${col};border-radius:4px"></div>
      </div>
      <div style="display:flex;gap:12px;font-size:.75rem;color:#888">
        <span>${fmtNum(w.totalLikes||0)} likes</span>
        ${(w.totalComments||0)>0?`<span>${fmtNum(w.totalComments)} comments</span>`:''}
        <span>${(w.videos||[]).length} videos tracked</span>
      </div>
    </div>`;
  }).join('');

  // Hashtag performance
  const tagMap = {};
  allVids.forEach(v => {
    const metric = v.views||0;
    const rawTags = [
      ...(Array.isArray(v.tags)?v.tags:[]),
      ...((v.hashtags||'').split(/[\s,]+/).filter(t=>t.startsWith('#')).map(t=>t.slice(1))),
    ];
    const seen = new Set();
    rawTags.forEach(t => {
      const k = String(t).replace(/^#/,'').trim().toLowerCase();
      if (k.length<2||seen.has(k)) return; seen.add(k);
      if (!tagMap[k]) tagMap[k]={sum:0,n:0};
      tagMap[k].sum+=metric; tagMap[k].n++;
    });
  });
  const topTags = Object.entries(tagMap)
    .filter(([,v])=>v.n>=1)
    .map(([k,v])=>({tag:k,avg:Math.round(v.sum/v.n),count:v.n}))
    .sort((a,b)=>b.avg-a.avg).slice(0,12);
  const maxTA = Math.max(1,...topTags.map(t=>t.avg));
  const tagRows = topTags.map((t,i)=>{
    const pct = Math.round(t.avg/maxTA*100);
    const col = i===0?color:i<3?color+'bb':'#2a2a5a';
    const tc  = i===0?color:i<3?color+'cc':'#666';
    return `<div style="display:flex;align-items:center;gap:8px;margin-bottom:6px">
      <div style="font-size:.75rem;color:${tc};width:100px;overflow:hidden;white-space:nowrap;text-overflow:ellipsis;flex-shrink:0">#${t.tag}</div>
      <div style="flex:1;background:#0a0a1a;border-radius:2px;height:6px;overflow:hidden">
        <div style="height:100%;width:${pct}%;background:${col};border-radius:2px"></div>
      </div>
      <div style="font-size:.75rem;color:${tc};font-weight:700;flex-shrink:0;width:40px;text-align:right">${fmtNum(t.avg)}</div>
      <div style="font-size:.7rem;color:#777;flex-shrink:0;width:22px">\u00d7${t.count}</div>
    </div>`;
  }).join('');
  const hashSection = topTags.length<2?'':
    `<div style="margin-top:24px;padding-top:20px;border-top:1px solid #1a1a38">
      <div style="font-size:.8rem;font-weight:700;color:#999;letter-spacing:.06em;margin-bottom:12px">HASHTAG PERFORMANCE \u2014 avg views per tag</div>
      <div style="columns:2;column-gap:20px">${tagRows}</div>
      <div style="font-size:.75rem;color:#888;margin-top:8px">Best: <b style="color:${color}">#${topTags[0].tag}</b> (${fmtNum(topTags[0].avg)} avg views)</div>
    </div>`;

  const _c1 = svgCumulativeViews(allVids, color), _c2 = svgDateVsViews(allVids, color);
  const chartsHtml = (_c1||_c2 ? `<div style="display:grid;grid-template-columns:1fr 1fr;gap:14px;margin:20px 0 14px">${_c1}${_c2}</div>` : '');

  // YouTube-specific charts: subscriber gauge, top videos bar, shorts vs videos
  let ytChartsHtml = '';
  if (plat === 'yt') {
    const totSubs = workers.reduce((s,w)=>{ const v=w.subscriberCount??-1; return v>=0?s+v:s; }, 0);
    const gauge   = totSubs >= 0 ? svgSubGauge(totSubs, 1000, color) : '';
    const row1 = gauge
      ? `<div style="width:200px;margin-bottom:14px">${gauge}</div>`
      : '';
    ytChartsHtml = row1;
  }

  return goalSection + statsHtml + chartsHtml + ytChartsHtml
    + `<div style="display:grid;grid-template-columns:3fr 2fr;gap:28px">
        <div>
          <div style="font-size:.8rem;font-weight:700;color:#999;letter-spacing:.06em;margin-bottom:2px">TOP VIDEOS (${allVids.length} tracked)</div>
          ${top5html||'<div style="color:#888;font-size:.8rem;padding:16px 0">No video data</div>'}
        </div>
        <div>
          <div style="font-size:.8rem;font-weight:700;color:#999;letter-spacing:.06em;margin-bottom:12px">PER CHANNEL</div>
          ${channelRows||'<div style="color:#888;font-size:.8rem">No channel data</div>'}
        </div>
       </div>${hashSection}`;
}

""";
    }

    private static String dashHtml3() {
        return """

async function loadPerformance() {
  const container = document.getElementById('live-content');
  container.innerHTML = '<div class="live-empty" style="color:#555">Fetching platform analytics…</div>';
  const data = await api('/api/performance');
  if (!data) { container.innerHTML = '<div class="live-empty" style="color:#ef5350">Failed to load analytics.</div>'; return; }

  const sections = [];

  // ── YouTube ──────────────────────────────────────────────────────────
  if (data.youtube && data.youtube.length) {
    const totViews = data.youtube.reduce((s, w) => s + (w.totalViews || 0), 0);
    const totLikes = data.youtube.reduce((s, w) => s + (w.totalLikes || 0), 0);
    const totComs  = data.youtube.reduce((s, w) => s + (w.totalComments || 0), 0);

    const workerBlocks = data.youtube.map((w, wi) => {
      if (!w.videos || !w.videos.length) return '';
      const maxViews = Math.max(1, ...w.videos.map(v => v.views || 0));
      const cards = w.videos.slice(0, 10).map(v => {
        const vPct = Math.round((v.views || 0) / maxViews * 100);
        const thumb = v.thumb
          ? `<a href="${v.url}" target="_blank"><img class="live-video-thumb" src="${v.thumb}" loading="lazy"></a>`
          : `<div class="live-video-thumb-ph"><img src="${FAVICON}youtube.com" width="24" height="24" style="opacity:.3"></div>`;
        return `<div class="live-video-card">
          ${thumb}
          <div class="live-video-title">${esc(v.title || v.id)}</div>
          <div class="live-eng-row">
            <div class="live-eng">👁&nbsp;<b>${fmtNum(v.views)}</b></div>
            <div class="live-eng">👍&nbsp;<b>${fmtNum(v.likes)}</b></div>
            <div class="live-eng">💬&nbsp;<b>${fmtNum(v.comments)}</b></div>
          </div>
          <div class="live-eng-bar-track"><div class="live-eng-bar-fill" style="width:${vPct}%;background:#ff6d00"></div></div>
          <div style="font-size:.6rem;color:#444">${fmt(v.at)}</div>
        </div>`;
      }).join('');
      const dotCol = WORKER_COLORS[wi % WORKER_COLORS.length];
      return `<div class="live-worker-section">
        <div class="live-worker-name">
          <span style="width:8px;height:8px;border-radius:50%;background:${dotCol};display:inline-block;flex-shrink:0"></span>
          ${esc(w.workerName)}
          <span style="font-size:.66rem;color:#444">· ${fmtNum(w.totalViews)} views · ${fmtNum(w.totalLikes)} likes · ${fmtNum(w.totalComments)} comments</span>
        </div>
        <div class="live-videos-grid">${cards}</div>
      </div>`;
    }).join('');

    sections.push(`<div class="live-section">
      <div class="live-plat-header">
        <div class="live-plat-icon"><img src="${FAVICON}youtube.com" width="18" height="18" style="border-radius:4px"></div>
        <div class="live-plat-name">YouTube</div>
        <div class="live-plat-totals">
          <div class="live-stat"><b style="color:#ff6d00">${fmtNum(totViews)}</b><span>views</span></div>
          <div class="live-stat"><b style="color:#ff6d00">${fmtNum(totLikes)}</b><span>likes</span></div>
          <div class="live-stat"><b style="color:#ff6d00">${fmtNum(totComs)}</b><span>comments</span></div>
        </div>
      </div>
      ${workerBlocks}
    </div>`);
  }

  // ── Facebook ─────────────────────────────────────────────────────────
  if (data.facebook && data.facebook.length) {
    const totViews = data.facebook.reduce((s, w) => s + (w.totalViews || 0), 0);
    const totLikes = data.facebook.reduce((s, w) => s + (w.totalLikes || 0), 0);

    const workerBlocks = data.facebook.map((w, wi) => {
      if (!w.videos || !w.videos.length) return '';
      const maxViews = Math.max(1, ...w.videos.map(v => v.views || 0));
      const cards = w.videos.slice(0, 10).map(v => {
        const vPct = Math.round((v.views || 0) / maxViews * 100);
        const thumbEl = v.thumb
          ? `<a href="${v.url}" target="_blank"><img class="live-video-thumb" src="${v.thumb}" loading="lazy" onerror="this.style.display='none'"></a>`
          : `<div class="live-video-thumb-ph"><img src="${FAVICON}facebook.com" width="24" height="24" style="opacity:.35"></div>`;
        return `<div class="live-video-card">
          ${thumbEl}
          <div class="live-video-title">${esc(v.title || v.id)}</div>
          <div class="live-eng-row">
            <div class="live-eng">👁&nbsp;<b>${fmtNum(v.views)}</b></div>
            <div class="live-eng">👍&nbsp;<b>${fmtNum(v.likes)}</b></div>
            <div class="live-eng">💬&nbsp;<b>${fmtNum(v.comments)}</b></div>
          </div>
          <div class="live-eng-bar-track"><div class="live-eng-bar-fill" style="width:${vPct}%;background:#1877f2"></div></div>
          <div style="font-size:.6rem;color:#444">${fmt(v.at)}</div>
        </div>`;
      }).join('');
      const dotCol = WORKER_COLORS[wi % WORKER_COLORS.length];
      return `<div class="live-worker-section">
        <div class="live-worker-name">
          <span style="width:8px;height:8px;border-radius:50%;background:${dotCol};display:inline-block;flex-shrink:0"></span>
          ${esc(w.workerName)}
          <span style="font-size:.66rem;color:#444">· ${fmtNum(w.totalViews)} views · ${fmtNum(w.totalLikes)} likes</span>
        </div>
        <div class="live-videos-grid">${cards}</div>
      </div>`;
    }).join('');

    sections.push(`<div class="live-section">
      <div class="live-plat-header">
        <div class="live-plat-icon"><img src="${FAVICON}facebook.com" width="18" height="18" style="border-radius:4px"></div>
        <div class="live-plat-name">Facebook</div>
        <div class="live-plat-totals">
          <div class="live-stat"><b style="color:#1877f2">${fmtNum(totViews)}</b><span>views</span></div>
          <div class="live-stat"><b style="color:#1877f2">${fmtNum(totLikes)}</b><span>likes</span></div>
        </div>
      </div>
      ${workerBlocks}
    </div>`);
  }

  // ── Instagram ─────────────────────────────────────────────────────────
  if (data.instagram && data.instagram.length) {
    const totPlays = data.instagram.reduce((s, w) => s + (w.totalPlays || 0), 0);
    const totLikes = data.instagram.reduce((s, w) => s + (w.totalLikes || 0), 0);
    const totComs  = data.instagram.reduce((s, w) => s + (w.totalComments || 0), 0);

    const workerBlocks = data.instagram.map((w, wi) => {
      if (!w.posts || !w.posts.length) return '';
      const maxEng = Math.max(1, ...w.posts.map(p => (p.plays || 0) + (p.likes || 0)));
      const cards = w.posts.slice(0, 10).map(p => {
        const eng = (p.plays || 0) + (p.likes || 0);
        const pct = Math.round(eng / maxEng * 100);
        const thumb = p.thumb
          ? `<a href="${p.url}" target="_blank"><img class="live-video-thumb" src="${p.thumb}" loading="lazy"></a>`
          : `<div class="live-video-thumb-ph"><img src="${FAVICON}instagram.com" width="24" height="24" style="opacity:.35"></div>`;
        return `<div class="live-video-card">
          ${thumb}
          <div class="live-video-title" style="color:#888">${p.type || 'Reel'} · ${fmt(p.at)}</div>
          <div class="live-eng-row">
            <div class="live-eng">▶&nbsp;<b>${fmtNum(p.plays)}</b></div>
            <div class="live-eng">❤&nbsp;<b>${fmtNum(p.likes)}</b></div>
            <div class="live-eng">💬&nbsp;<b>${fmtNum(p.comments)}</b></div>
          </div>
          <div class="live-eng-bar-track"><div class="live-eng-bar-fill" style="width:${pct}%;background:linear-gradient(90deg,#833ab4,#fd1d1d,#fcb045)"></div></div>
        </div>`;
      }).join('');
      const dotCol = WORKER_COLORS[wi % WORKER_COLORS.length];
      return `<div class="live-worker-section">
        <div class="live-worker-name">
          <span style="width:8px;height:8px;border-radius:50%;background:${dotCol};display:inline-block;flex-shrink:0"></span>
          ${esc(w.workerName)}
          <span style="font-size:.66rem;color:#444">· ${fmtNum(w.totalPlays)} plays · ${fmtNum(w.totalLikes)} likes · ${fmtNum(w.totalComments)} comments</span>
        </div>
        <div class="live-videos-grid">${cards}</div>
      </div>`;
    }).join('');

    sections.push(`<div class="live-section">
      <div class="live-plat-header">
        <div class="live-plat-icon"><img src="${FAVICON}instagram.com" width="18" height="18" style="border-radius:4px"></div>
        <div class="live-plat-name">Instagram</div>
        <div class="live-plat-totals">
          <div class="live-stat"><b style="color:#e1306c">${fmtNum(totPlays)}</b><span>plays</span></div>
          <div class="live-stat"><b style="color:#e1306c">${fmtNum(totLikes)}</b><span>likes</span></div>
          <div class="live-stat"><b style="color:#e1306c">${fmtNum(totComs)}</b><span>comments</span></div>
        </div>
      </div>
      ${workerBlocks}
    </div>`);
  }

  if (!sections.length) {
    container.innerHTML = '<div class="live-empty">No analytics data yet — upload some videos first.</div>';
    return;
  }
  container.innerHTML = sections.join('');
}

// ── Refresh loop ──────────────────────────────────────────────────────
async function refresh() {
  await Promise.all([loadStats(), loadWorkers()]);
  pollWorkerStatus();
}
refresh();
setInterval(refresh, 8000);
</script>
</body>
</html>
""";
    }
}
