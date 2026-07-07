package com.generator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.generator.config.AppConfig;
import com.generator.config.AppConfig.PlatformConfig;
import com.generator.config.WorkerConfig;
import com.generator.service.MetadataHumanizerService;
import com.generator.service.MetadataHumanizerService.HumanizedMeta;
import com.generator.service.TrendingHashtagService;
import com.generator.upload.*;
import okhttp3.OkHttpClient;

import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Orchestrator: reads downloaded viral videos, humanizes metadata via Groq,
 * then uploads to random platforms (excluding source).
 *
 * Run: java -cp target/generator-fat.jar com.generator.OrchestratorMain
 */
public class OrchestratorMain {

    static final boolean IS_MANUAL    = "true".equals(System.getProperty("manual"));
    static final boolean FORCE_BUDGET = "true".equals(System.getProperty("force.budget"));
    static final int DELAY_MIN_MS = IS_MANUAL ? 0 : 25_000;
    static final int DELAY_MAX_MS = IS_MANUAL ? 1 : 120_000;

    static final Map<String, PlatformConfig> PLATFORM_LIMITS  = AppConfig.PLATFORM_LIMITS;
    static final Map<String, Integer>        PLATFORM_MAX_SECS = AppConfig.PLATFORM_MAX_SECS;

    @FunctionalInterface
    interface UploadFn {
        String upload(Path video, String title, String description, String hashtags) throws Exception;
    }

    public static void main(String[] args) throws Exception {
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        System.out.println("=".repeat(60));
        System.out.println("  Orchestrator started at " + ts);
        System.out.println("=".repeat(60));

        Random rnd = new Random();
        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(30))
                .readTimeout(Duration.ofMinutes(5))
                .writeTimeout(Duration.ofMinutes(5))
                .build();
        ObjectMapper mapper = new ObjectMapper();

        WorkerConfig[] workers = mapper.readValue(new java.io.File(AppConfig.WORKERS_CONFIG), WorkerConfig[].class);

        TrendingHashtagService   trending  = new TrendingHashtagService(client, mapper);
        MetadataHumanizerService humanizer = new MetadataHumanizerService(client, mapper);

        String trendingHashtags = trending.getTrendingHashtags();
        System.out.println("Trending: " + trendingHashtags + "\n");

        // Platforms explicitly requested by the dashboard manual run selector
        Set<String> forcePlatforms = new LinkedHashSet<>();
        String tprop = System.getProperty("target.platforms", "").trim();
        if (!tprop.isEmpty()) {
            for (String p : tprop.split(",")) {
                String pt = p.trim();
                if (!pt.isEmpty()) forcePlatforms.add(pt);
            }
            System.out.println("  Forced platforms: " + forcePlatforms);
        }

        // Run each enabled worker sequentially — each has its own credentials and upload log
        for (WorkerConfig w : workers) {
            if (!w.isEnabled()) {
                System.out.println("\n[SKIP] Worker " + w.id() + " (" + w.name() + ") — disabled");
                continue;
            }
            System.out.println("\n" + "─".repeat(60));
            System.out.println("  Worker: " + w.id() + " (" + w.name() + ")");
            System.out.println("─".repeat(60));
            runWorker(w, client, mapper, humanizer, trendingHashtags, forcePlatforms, rnd);
        }

        System.out.println("\n" + "=".repeat(60));
        System.out.println("  All workers done.");
        System.out.println("  " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        System.out.println("=".repeat(60));
    }

    private static void runWorker(WorkerConfig w, OkHttpClient client, ObjectMapper mapper,
            MetadataHumanizerService humanizer, String trendingHashtags,
            Set<String> forcePlatforms, Random rnd) throws Exception {

        YouTubeUploadService     youtube     = new YouTubeUploadService(w.youtube().tokenDir(), w.youtube().resolvedSecretsFile());
        FacebookUploadService    facebook    = w.facebook() != null && w.facebook().isConfigured()
                ? new FacebookUploadService(client, mapper, w.facebook().pageId(), w.facebook().userToken()) : null;
        InstagramUploadService   instagram   = w.instagram() != null && w.instagram().isConfigured()
                ? new InstagramUploadService(client, mapper, w.instagram().userId(), w.instagram().accessToken()) : null;
        DailymotionUploadService dailymotion = w.dailymotion() != null && w.dailymotion().isConfigured()
                ? new DailymotionUploadService(client, mapper, w.dailymotion().apiKey(), w.dailymotion().apiSecret(), w.dailymotion().resolvedTokenFile()) : null;

        // Per-worker upload log — prevents cross-worker dedup (different pages can post same video)
        SimpleTracker tracker = new SimpleTracker(Path.of(w.uploadLogPath()), mapper);

        Map<String, UploadFn> uploaders = new LinkedHashMap<>();
        uploaders.put("youtube-short",  (p, t, d, h) -> youtube.uploadShort(p, t, d, h));
        uploaders.put("youtube-video",  (p, t, d, h) -> youtube.uploadVideo(p, t, d, h));
        if (instagram != null) uploaders.put("instagram-reel", (p, t, d, h) -> instagram.uploadReel(p, t, d, h));
        if (facebook    != null) uploaders.put("facebook-reel",  (p, t, d, h) -> facebook.uploadReel(p, t, d, h));
        if (facebook    != null) uploaders.put("facebook-video", (p, t, d, h) -> facebook.uploadVideo(p, t, d, h));
        if (dailymotion != null) uploaders.put("dailymotion",    (p, t, d, h) -> dailymotion.upload(p, t, d, h));

        if (FORCE_BUDGET) System.out.println("  ⚡ FORCE_BUDGET=true — daily limits bypassed");
        System.out.println("  Daily budget:");
        PLATFORM_LIMITS.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
            int used = tracker.countToday(e.getKey());
            int max  = e.getValue().dailyMax();
            String bar = "[" + "#".repeat(used) + ".".repeat(Math.max(0, max - used)) + "]";
            System.out.printf("    %-16s %s %d/%d%n", e.getKey(), bar, used, max);
        });

        // ── Pool pre-flight ───────────────────────────────────────────────────
        System.out.println("  Pool check (eligible videos per platform):");
        for (String platform : uploaders.keySet()) {
            if (!forcePlatforms.isEmpty() && !forcePlatforms.contains(platform)) continue;
            int eligible = 0;
            int tooLarge = 0, tooLong = 0, alreadyUploaded = 0, prevFailed = 0, overBudget = 0;
            int remaining = FORCE_BUDGET ? Integer.MAX_VALUE
                    : Math.max(0, (PLATFORM_LIMITS.containsKey(platform) ? PLATFORM_LIMITS.get(platform).dailyMax() : 0) - tracker.countToday(platform));
            for (String src : List.of("tiktok", "bluesky", "dailymotion", "reddit", "twitter")) {
                if (platform.equals(src)) continue; // source exclusion
                Path meta = Path.of(AppConfig.VIRAL_REELS_DIR, src, "metadata.json");
                if (!Files.exists(meta)) continue;
                JsonNode videos = mapper.readTree(meta.toFile());
                for (JsonNode v : videos) {
                    String file = v.path("downloadedFile").asText("");
                    if (file.isEmpty()) continue;
                    Path vp = Path.of(AppConfig.VIRAL_REELS_DIR, src, file);
                    if (!Files.exists(vp)) continue;
                    String pid = v.path("postId").asText("");
                    if (tracker.isUploaded(file, platform) || tracker.isUploadedByPostId(pid, platform)) { alreadyUploaded++; continue; }
                    if (!FORCE_BUDGET && tracker.countToday(platform) >= (PLATFORM_LIMITS.containsKey(platform) ? PLATFORM_LIMITS.get(platform).dailyMax() : 0)) { overBudget++; continue; }
                    if (tracker.hasFailed(file, platform)) { prevFailed++; continue; }
                    int dur = v.path("durationSeconds").asInt(0);
                    if (dur <= 0) dur = probeDuration(vp);
                    if (dur > 0 && dur < 30) { tooLong++; continue; } // sub-30s too short for algorithm
                    Integer maxSec = PLATFORM_MAX_SECS.get(platform);
                    if (maxSec != null && dur > 0 && dur > maxSec) { tooLong++; continue; }
                    if ("mastodon".equals(platform) && vp.toFile().length() > 95L * 1024 * 1024) { tooLarge++; continue; }
                    eligible++;
                }
            }
            String issues = "";
            if (alreadyUploaded > 0) issues += " " + alreadyUploaded + " uploaded";
            if (tooLong > 0)         issues += " " + tooLong + " too-long";
            if (tooLarge > 0)        issues += " " + tooLarge + " too-large";
            if (prevFailed > 0)      issues += " " + prevFailed + " prev-failed";
            if (overBudget > 0)      issues += " budget-full";
            String remainStr = remaining == Integer.MAX_VALUE ? "∞" : String.valueOf(remaining);
            String status;
            if (!FORCE_BUDGET && tracker.isRateLimited(platform)) {
                status = "⛔ RATE-LIMITED (resets " + tracker.getRateLimitResetStr(platform) + ")";
            } else {
                status = eligible == 0 ? "⚠ NONE" : eligible < remaining ? "⚠ SHORT" : "✓";
            }
            System.out.printf("    %-16s %s  %d eligible / %s needed%s%n", platform, status, eligible, remainStr, issues);
        }
        System.out.println();

        final int[] uploadCount = {0};
        // per-platform tracking for final summary
        Map<String, List<String>> runSuccesses   = new LinkedHashMap<>();
        Map<String, List<String>> runFailures    = new LinkedHashMap<>();
        Map<String, Set<String>>  platformSkipReasons = new LinkedHashMap<>();
        final boolean[] runCompleted = {false};

        // Shutdown hook: fires on SIGTERM (Stop button) — logs partial results before JVM exits
        Thread shutdownHook = new Thread(() -> {
            if (runCompleted[0]) return; // normal exit already printed the summary
            int failed = runFailures.values().stream().mapToInt(List::size).sum();
            System.out.println("\n" + "=".repeat(60));
            System.out.println("  ⚠ Run stopped. " + uploadCount[0] + " succeeded · " + failed + " failed (partial)");
            Set<String> all = new LinkedHashSet<>(runSuccesses.keySet());
            all.addAll(runFailures.keySet());
            if (!all.isEmpty()) {
                System.out.println("\n  This run (partial):");
                for (String p : all) {
                    for (String t : runSuccesses.getOrDefault(p, List.of()))
                        System.out.printf("    [OK]   %-16s %s%n", p, t);
                    for (String entry : runFailures.getOrDefault(p, List.of()))
                        System.out.printf("    [FAIL] %-16s %s%n", p, entry);
                }
            }
            System.out.println("=".repeat(60));
        });
        Runtime.getRuntime().addShutdownHook(shutdownHook);

        // ── Build combined video pool from all sources, sorted least-uploaded first ──
        List<Map.Entry<String, JsonNode>> pool = new ArrayList<>();
        for (String source : List.of("tiktok", "bluesky", "dailymotion", "reddit", "twitter")) {
            Path metaFile = Path.of(AppConfig.VIRAL_REELS_DIR, source, "metadata.json");
            if (!Files.exists(metaFile)) { System.out.println("[" + source + "] metadata.json not found — skipping."); continue; }
            JsonNode videos = mapper.readTree(metaFile.toFile());
            if (!videos.isArray()) continue;
            for (JsonNode v : videos) {
                String file = v.path("downloadedFile").asText("");
                if (!file.isEmpty() && Files.exists(Path.of(AppConfig.VIRAL_REELS_DIR, source, file)))
                    pool.add(Map.entry(source, v));
            }
        }
        pool.sort(Comparator.comparingInt(e -> tracker.uploadCount(e.getValue().path("downloadedFile").asText(""))));
        System.out.println("  Pool: " + pool.size() + " video(s) across all sources.\n");

        // Cached humanization and duration results — avoid re-calling Groq for the same file
        Map<String, HumanizedMeta> metaCache = new HashMap<>();
        Map<String, Integer>       durCache  = new HashMap<>();

        // ── Platform-first upload loop ─────────────────────────────────────────
        // For each platform: find the best eligible video and retry on failure.
        List<String> platformOrder = forcePlatforms.isEmpty()
                ? new ArrayList<>(uploaders.keySet())
                : new ArrayList<>(forcePlatforms);

        for (String platform : platformOrder) {


            // Platform-level gates
            if (!FORCE_BUDGET && tracker.isRateLimited(platform)) {
                platformSkipReasons.computeIfAbsent(platform, k -> new LinkedHashSet<>())
                        .add("rate-limited until " + tracker.getRateLimitResetStr(platform));
                System.out.println("  ⛔ [" + platform + "] rate limited — skipping until " + tracker.getRateLimitResetStr(platform));
                continue;
            }
            PlatformConfig cfg = PLATFORM_LIMITS.get(platform);
            if (!FORCE_BUDGET && cfg != null && tracker.countToday(platform) >= cfg.dailyMax()) {
                platformSkipReasons.computeIfAbsent(platform, k -> new LinkedHashSet<>()).add("daily budget-full");
                continue;
            }

            System.out.println("\n  [" + platform + "] searching pool...");
            boolean succeeded = false;
            int consecutiveFailures = 0;

            for (Map.Entry<String, JsonNode> entry : pool) {
                if (succeeded) break;
                if (consecutiveFailures >= 3) {
                    platformSkipReasons.computeIfAbsent(platform, k -> new LinkedHashSet<>()).add("stopped after 3 failures");
                    System.out.println("  ⚠ [" + platform + "] stopped after 3 consecutive failures");
                    break;
                }

                String   source         = entry.getKey();
                JsonNode video          = entry.getValue();
                String   downloadedFile = video.path("downloadedFile").asText("");
                String   postId         = video.path("postId").asText("");
                Path     videoPath      = Path.of(AppConfig.VIRAL_REELS_DIR, source, downloadedFile);

                // Per-video eligibility checks
                if (source.equals(platform)) {
                    platformSkipReasons.computeIfAbsent(platform, k -> new LinkedHashSet<>()).add("source platform");
                    continue;
                }
                if (tracker.isUploaded(downloadedFile, platform) || tracker.isUploadedByPostId(postId, platform)) {
                    platformSkipReasons.computeIfAbsent(platform, k -> new LinkedHashSet<>()).add("already uploaded");
                    continue;
                }
                if (tracker.hasFailed(downloadedFile, platform)) {
                    platformSkipReasons.computeIfAbsent(platform, k -> new LinkedHashSet<>()).add("previously failed");
                    continue;
                }
                int dur = durCache.computeIfAbsent(downloadedFile, k -> {
                    int d = video.path("durationSeconds").asInt(0);
                    return d > 0 ? d : probeDuration(videoPath);
                });
                Integer maxSec = PLATFORM_MAX_SECS.get(platform);
                if (maxSec != null && dur > 0 && dur > maxSec) {
                    platformSkipReasons.computeIfAbsent(platform, k -> new LinkedHashSet<>()).add("too long (" + dur + "s > " + maxSec + "s)");
                    continue;
                }
                if ("mastodon".equals(platform) && videoPath.toFile().length() > 95L * 1024 * 1024) {
                    platformSkipReasons.computeIfAbsent(platform, k -> new LinkedHashSet<>()).add("file too large");
                    continue;
                }

                // Humanize — cached so Groq is called at most once per video file per run
                if (!metaCache.containsKey(downloadedFile)) {
                    String origTitle = video.path("title").asText(postId.isEmpty() ? "video" : postId);
                    String origDesc  = video.path("description").asText(null);
                    List<String> origTags = new ArrayList<>();
                    for (JsonNode ht : video.path("hashtags")) origTags.add(ht.asText());
                    try {
                        metaCache.put(downloadedFile, humanizer.humanize(origTitle, origDesc, origTags, trendingHashtags, w.niche(), false));
                    } catch (Exception humEx) {
                        System.out.println("  [SKIP] humanizer failed for " + downloadedFile + ": " + humEx.getMessage());
                        continue;
                    }
                }
                HumanizedMeta meta = metaCache.get(downloadedFile);

                System.out.println("  File:  " + downloadedFile + (dur > 0 ? " (" + dur + "s)" : ""));
                System.out.println("  Title: " + meta.title());

                int delaySec = (DELAY_MIN_MS + rnd.nextInt(Math.max(1, DELAY_MAX_MS - DELAY_MIN_MS))) / 1000;
                System.out.printf("  [%s] waiting %ds...%n", platform, delaySec);
                Thread.sleep((long) delaySec * 1000);

                try {
                    String desc = withSocialLinks(platform, meta.description());
                    String url = uploaders.get(platform).upload(videoPath, meta.title(), desc, meta.hashtags());
                    tracker.markUploaded(downloadedFile, postId, platform, meta.title(), desc, meta.hashtags(), url);
                    runSuccesses.computeIfAbsent(platform, k -> new ArrayList<>()).add(meta.title());
                    System.out.println("  [OK]   " + platform + " -> " + url);
                    uploadCount[0]++;
                    consecutiveFailures = 0;
                    succeeded = true;
                } catch (Exception e) {
                    String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    System.out.println("  [FAIL] " + platform + " / " + downloadedFile + ": " + errMsg);
                    runFailures.computeIfAbsent(platform, k -> new ArrayList<>()).add(meta.title() + " — " + errMsg);
                    try { tracker.markFailed(downloadedFile, platform, meta.title(), errMsg); } catch (Exception ignored) {}
                    if (isRateLimitError(errMsg)) {
                        Instant resetAt = nextResetTime(platform, Instant.now());
                        String resetStr = resetAt.atZone(ZoneId.of("UTC"))
                                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + " UTC";
                        try { tracker.markRateLimited(platform, resetAt); } catch (Exception ignored2) {}
                        System.out.println("  ⛔ [" + platform + "] rate limit — blocked until " + resetStr);
                        if ("youtube-short".equals(platform) || "youtube-video".equals(platform)) {
                            String sibling = "youtube-short".equals(platform) ? "youtube-video" : "youtube-short";
                            try { tracker.markRateLimited(sibling, resetAt); } catch (Exception ignored3) {}
                            System.out.println("  ⛔ [" + sibling + "] also blocked (shared YouTube quota) until " + resetStr);
                        }
                        break; // stop trying other videos for this rate-limited platform
                    }
                    consecutiveFailures++;
                    // Non-rate-limit failure: automatically try next video in pool
                }
            }
        }

        runCompleted[0] = true; // tell shutdown hook the run finished normally
        int totalFailed = runFailures.values().stream().mapToInt(List::size).sum();
        System.out.println("\n" + "=".repeat(60));
        System.out.println("  Done. " + uploadCount[0] + " succeeded · " + totalFailed + " failed");

        printPlatformSummary(tracker, runSuccesses, runFailures, platformSkipReasons, FORCE_BUDGET);
        System.out.println("  " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        System.out.println("=".repeat(60));
    }

    /** Appends YouTube/Facebook/Instagram links to descriptions for Bluesky and Mastodon posts. */
    private static String withSocialLinks(String platform, String description) {
        if (!"bluesky".equals(platform) && !"mastodon".equals(platform)) return description;
        StringBuilder sb = new StringBuilder(description != null ? description : "");
        if (!AppConfig.YOUTUBE_CHANNEL_URL.isEmpty())
            sb.append("\n\n▶ YouTube: ").append(AppConfig.YOUTUBE_CHANNEL_URL);
        if (!AppConfig.FACEBOOK_PAGE_URL.isEmpty())
            sb.append("\n📘 Facebook: ").append(AppConfig.FACEBOOK_PAGE_URL);
        if (!AppConfig.INSTAGRAM_PAGE_URL.isEmpty())
            sb.append("\n📸 Instagram: ").append(AppConfig.INSTAGRAM_PAGE_URL);
        return sb.toString();
    }

    /** Probe actual video duration with ffprobe; returns 0 on failure. */
    private static int probeDuration(Path videoPath) {
        Process p = null;
        try {
            String ffprobe = resolveBin("ffprobe");
            ProcessBuilder pb = new ProcessBuilder(ffprobe,
                "-v", "error", "-show_entries", "format=duration",
                "-of", "default=noprint_wrappers=1:nokey=1",
                videoPath.toAbsolutePath().toString());
            pb.redirectErrorStream(true);
            p = pb.start();
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return 0;
            }
            String out = new String(p.getInputStream().readAllBytes()).trim();
            return (int) Double.parseDouble(out);
        } catch (Exception e) {
            if (p != null) p.destroyForcibly();
            return 0;
        }
    }

    private static String resolveBin(String name) {
        for (String prefix : new String[]{"/opt/homebrew/bin/", "/usr/local/bin/"}) {
            java.io.File f = new java.io.File(prefix + name);
            if (f.canExecute()) return f.getAbsolutePath();
        }
        return name;
    }

    /** Returns true if an upload exception looks like a platform rate-limit or quota error. */
    static boolean isRateLimitError(String msg) {
        if (msg == null) return false;
        String m = msg.toLowerCase();
        return m.contains("429")
            || m.contains("rate limit")
            || m.contains("ratelimit")
            || m.contains("too many")
            || m.contains("quotaexceeded")
            || m.contains("userratelimit")
            || m.contains("daily_limit")
            || m.contains("application request limit")
            || m.contains("spam block");
    }

    /**
     * Compute when the rate limit for a platform will reset.
     * YouTube quota resets at midnight Pacific Time.
     * Facebook/Instagram/Bluesky reset at the next hour.
     * Dailymotion resets at midnight UTC.
     * Mastodon resets within 5 minutes.
     */
    static Instant nextResetTime(String platform, Instant hitAt) {
        switch (platform) {
            case "youtube-short":
            case "youtube-video": {
                // YouTube Data API v3 quota resets at midnight Pacific Time
                ZoneId pt = ZoneId.of("America/Los_Angeles");
                ZonedDateTime midnight = hitAt.atZone(pt).toLocalDate().plusDays(1).atStartOfDay(pt);
                return midnight.toInstant();
            }
            case "dailymotion": {
                // Dailymotion daily quota resets at midnight UTC
                ZoneId utc = ZoneId.of("UTC");
                ZonedDateTime midnight = hitAt.atZone(utc).toLocalDate().plusDays(1).atStartOfDay(utc);
                return midnight.toInstant();
            }
            case "mastodon": {
                // Mastodon rate limits are short — reset in 5 minutes
                long epoch5 = hitAt.getEpochSecond() / 300;
                return Instant.ofEpochSecond((epoch5 + 1) * 300);
            }
            default: {
                // Facebook, Instagram, Bluesky — reset at top of next hour
                long epochHour = hitAt.getEpochSecond() / 3600;
                return Instant.ofEpochSecond((epochHour + 1) * 3600);
            }
        }
    }

    private static void printPlatformSummary(SimpleTracker tracker,
            Map<String, List<String>> runSuccesses, Map<String, List<String>> runFailures,
            Map<String, Set<String>> platformSkipReasons, boolean forceBudget) {
        System.out.println("\n  Platform summary:");
        System.out.printf("    %-16s  %-14s  %-38s  %s%n", "Platform", "This run", "Why", "Today's budget");
        System.out.println("    " + "-".repeat(88));
        PLATFORM_LIMITS.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(e -> {
                String platform = e.getKey();
                int dailyMax = e.getValue().dailyMax();
                int used = tracker.countToday(platform);
                String bar = "[" + "#".repeat(used) + ".".repeat(Math.max(0, dailyMax - used)) + "] " + used + "/" + dailyMax;

                List<String> ok  = runSuccesses.getOrDefault(platform, List.of());
                List<String> bad = runFailures.getOrDefault(platform, List.of());
                Set<String>  why = platformSkipReasons.getOrDefault(platform, Set.of());

                String runStatus;
                String reason = "";
                if (!ok.isEmpty() && bad.isEmpty()) {
                    runStatus = "✓ " + ok.size() + " ok";
                } else if (ok.isEmpty() && !bad.isEmpty()) {
                    runStatus = "✗ " + bad.size() + " failed";
                    // Extract error from first failure entry (format: "title — error")
                    String first = bad.get(0);
                    int dash = first.lastIndexOf(" — ");
                    String err = dash >= 0 ? first.substring(dash + 3) : first;
                    reason = err.length() > 38 ? err.substring(0, 35) + "..." : err;
                } else if (!ok.isEmpty()) {
                    runStatus = "✓ " + ok.size() + " / ✗ " + bad.size();
                    String first = bad.get(0);
                    int dash = first.lastIndexOf(" — ");
                    String err = dash >= 0 ? first.substring(dash + 3) : first;
                    reason = err.length() > 38 ? err.substring(0, 35) + "..." : err;
                } else if (!forceBudget && tracker.isRateLimited(platform)) {
                    runStatus = "⛔ rate-limited";
                    reason = "resets " + tracker.getRateLimitResetStr(platform);
                } else if (!forceBudget && used >= dailyMax) {
                    runStatus = "● budget-full";
                } else {
                    runStatus = "– skipped";
                    reason = why.isEmpty() ? "pool empty" : String.join(", ", why);
                    if (reason.length() > 38) reason = reason.substring(0, 35) + "...";
                }

                System.out.printf("    %-16s  %-14s  %-38s  %s%n", platform, runStatus, reason, bar);
            });
        System.out.println();
    }

    // ── Upload tracker ────────────────────────────────────────────────────
    static class SimpleTracker {
        private final Path       logFile;
        private final ObjectMapper mapper;
        private ObjectNode       log;
        // NOT a field — always use LocalDate.now() so runs spanning midnight log to the correct date

        SimpleTracker(Path logFile, ObjectMapper mapper) throws Exception {
            this.logFile = logFile;
            this.mapper  = mapper;
            Files.createDirectories(logFile.getParent());
            this.log = mapper.createObjectNode(); // default: empty
            if (Files.exists(logFile) && logFile.toFile().length() > 0) {
                try {
                    JsonNode parsed = mapper.readTree(logFile.toFile());
                    if (parsed != null && parsed.isObject()) this.log = (ObjectNode) parsed;
                } catch (Exception ignored) {
                    System.out.println("[Tracker] " + logFile.getFileName() + " is corrupt — starting fresh.");
                }
            }
            if (!log.has("uploads"))         log.set("uploads",         mapper.createObjectNode());
            if (!log.has("daily"))           log.set("daily",           mapper.createObjectNode());
            if (!log.has("failures"))        log.set("failures",        mapper.createObjectNode());
            if (!log.has("rateLimits"))      log.set("rateLimits",      mapper.createObjectNode());
            if (!log.has("uploadedPostIds")) log.set("uploadedPostIds", mapper.createObjectNode());
            if (!log.has("runEvents"))       log.set("runEvents",       mapper.createArrayNode());
        }

        // Old log entries used "facebook", "instagram", "youtube" before the split.
        // Treat any of those legacy names as matching the new split variants.
        private static final Map<String, String> LEGACY = Map.of(
            "facebook-reel",  "facebook",
            "facebook-video", "facebook",
            "instagram-reel", "instagram",
            "youtube-short",  "youtube",
            "youtube-video",  "youtube"
        );

        // Platforms that share the same channel — uploading to any one blocks the others.
        // Prevents the same video appearing twice on the same account (e.g. as both a
        // Short and a regular video, or as both a Reel and a regular Facebook video).
        // FB and Instagram are both Meta platforms: the same video on both risks cross-platform
        // suppression, so instagram-reel is exclusive with facebook-* within the same worker.
        public static final Map<String, Set<String>> EXCLUSIVE_PLATFORMS = Map.of(
            "youtube-short",  Set.of("youtube-video", "youtube"),
            "youtube-video",  Set.of("youtube-short", "youtube"),
            "facebook-reel",  Set.of("facebook-video", "facebook", "instagram-reel"),
            "facebook-video", Set.of("facebook-reel",  "facebook", "instagram-reel"),
            "instagram-reel", Set.of("facebook-reel",  "facebook-video", "facebook")
        );

        /** How many platform uploads this video file has accumulated so far. */
        int uploadCount(String videoFile) {
            JsonNode uploads = log.path("uploads").path(videoFile);
            return uploads.isArray() ? uploads.size() : 0;
        }

        boolean isUploadedByPostId(String postId, String platform) {
            if (postId == null || postId.isEmpty()) return false;
            JsonNode byPostId = log.path("uploadedPostIds").path(postId);
            if (!byPostId.isArray()) return false;
            String legacy = LEGACY.get(platform);
            Set<String> exclusives = EXCLUSIVE_PLATFORMS.getOrDefault(platform, Set.of());
            for (JsonNode n : byPostId) {
                String p = n.isTextual() ? n.asText() : n.path("platform").asText();
                if (p.equals(platform))                 return true;
                if (legacy != null && p.equals(legacy)) return true;
                if (exclusives.contains(p))             return true;
            }
            return false;
        }

        boolean isUploaded(String videoFile, String platform) {
            JsonNode uploads = log.path("uploads").path(videoFile);
            if (!uploads.isArray()) return false;
            String legacy = LEGACY.get(platform);
            Set<String> exclusives = EXCLUSIVE_PLATFORMS.getOrDefault(platform, Set.of());
            for (JsonNode n : uploads) {
                String p = n.isTextual() ? n.asText() : n.path("platform").asText();
                if (p.equals(platform))                 return true;  // exact match
                if (legacy != null && p.equals(legacy)) return true;  // legacy name match
                if (exclusives.contains(p))             return true;  // sibling on same channel — skip
            }
            return false;
        }

        int countToday(String platform) {
            return log.path("daily").path(LocalDate.now().toString()).path(platform).asInt(0);
        }

        int countAll(String platform) {
            int total = 0;
            for (JsonNode day : log.path("daily")) total += day.path(platform).asInt(0);
            return total;
        }

        /** Append a run event (info/skip/complete) visible in the dashboard log pane. Keeps last 500 entries. */
        void logEvent(String type, String platform, String message) {
            try {
                ArrayNode events = (ArrayNode) log.get("runEvents");
                ObjectNode e = mapper.createObjectNode();
                e.put("type",     type);
                e.put("at",       java.time.Instant.now().toString());
                if (platform != null && !platform.isEmpty()) e.put("platform", platform);
                e.put("message",  message);
                events.add(e);
                // Keep only the last 500 events
                while (events.size() > 500) events.remove(0);
                mapper.writerWithDefaultPrettyPrinter().writeValue(logFile.toFile(), log);
            } catch (Exception ignored) {}
        }

        /** All lowercase titles already uploaded to the given platform — for collision detection. */
        java.util.Set<String> getUsedTitles(String platform) {
            java.util.Set<String> titles = new java.util.HashSet<>();
            log.path("uploads").fields().forEachRemaining(e -> {
                for (JsonNode entry : e.getValue()) {
                    if (platform.equals(entry.path("platform").asText(""))) {
                        String t = entry.path("title").asText("").trim().toLowerCase();
                        if (!t.isEmpty()) titles.add(t);
                    }
                }
            });
            return titles;
        }

        boolean hasFailed(String videoFile, String platform) {
            JsonNode entries = log.path("failures").path(videoFile);
            if (!entries.isArray()) return false;
            for (JsonNode n : entries) {
                if (platform.equals(n.path("platform").asText(""))) return true;
            }
            return false;
        }

        void markFailed(String videoFile, String platform, String title, String error) throws Exception {
            if (!log.has("failures")) log.set("failures", mapper.createObjectNode());
            ObjectNode failures = (ObjectNode) log.get("failures");
            if (!failures.has(videoFile)) failures.set(videoFile, mapper.createArrayNode());
            ObjectNode entry = mapper.createObjectNode();
            entry.put("platform", platform);
            entry.put("failedAt", java.time.Instant.now().toString());
            entry.put("title",    title != null ? title : "");
            entry.put("error",    error != null ? error : "unknown");
            ((ArrayNode) failures.get(videoFile)).add(entry);
            mapper.writerWithDefaultPrettyPrinter().writeValue(logFile.toFile(), log);
        }

        boolean isRateLimited(String platform) {
            JsonNode rl = log.path("rateLimits").path(platform);
            if (rl.isMissingNode()) return false;
            String coolUntil = rl.path("coolUntil").asText("");
            if (coolUntil.isEmpty()) return false;
            return Instant.parse(coolUntil).isAfter(Instant.now());
        }

        String getRateLimitResetStr(String platform) {
            String coolUntil = log.path("rateLimits").path(platform).path("coolUntil").asText("");
            if (coolUntil.isEmpty()) return "unknown";
            return Instant.parse(coolUntil)
                .atZone(ZoneId.of("UTC"))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + " UTC";
        }

        void markRateLimited(String platform, Instant coolUntil) throws Exception {
            ObjectNode rl = (ObjectNode) log.get("rateLimits");
            ObjectNode entry = mapper.createObjectNode();
            entry.put("hitAt",     Instant.now().toString());
            entry.put("coolUntil", coolUntil.toString());
            rl.set(platform, entry);
            mapper.writerWithDefaultPrettyPrinter().writeValue(logFile.toFile(), log);
        }

        void markUploaded(String videoFile, String postId, String platform, String title, String description, String hashtags, String url) throws Exception {
            ObjectNode uploads = (ObjectNode) log.get("uploads");
            if (!uploads.has(videoFile)) uploads.set(videoFile, mapper.createArrayNode());
            ObjectNode entry = mapper.createObjectNode();
            entry.put("platform",    platform);
            entry.put("uploadedAt",  java.time.Instant.now().toString());
            entry.put("url",         url         != null ? url         : "");
            entry.put("title",       title       != null ? title       : "");
            entry.put("description", description != null ? description : "");
            entry.put("hashtags",    hashtags    != null ? hashtags    : "");
            ((ArrayNode) uploads.get(videoFile)).add(entry);

            // Also track by postId so re-downloaded files (after 2-day cleanup) are not re-uploaded
            if (postId != null && !postId.isEmpty()) {
                ObjectNode byPostId = (ObjectNode) log.get("uploadedPostIds");
                if (!byPostId.has(postId)) byPostId.set(postId, mapper.createArrayNode());
                ObjectNode pidEntry = mapper.createObjectNode();
                pidEntry.put("platform",   platform);
                pidEntry.put("uploadedAt", java.time.Instant.now().toString());
                pidEntry.put("videoFile",  videoFile);
                ((ArrayNode) byPostId.get(postId)).add(pidEntry);
            }

            String today = LocalDate.now().toString();
            ObjectNode daily = (ObjectNode) log.get("daily");
            if (!daily.has(today)) daily.set(today, mapper.createObjectNode());
            ObjectNode dayNode = (ObjectNode) daily.get(today);
            dayNode.put(platform, dayNode.path(platform).asInt(0) + 1);

            mapper.writerWithDefaultPrettyPrinter().writeValue(logFile.toFile(), log);
        }
    }
}
