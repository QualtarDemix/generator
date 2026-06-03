package com.generator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.generator.config.AppConfig;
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
    static final int MIN_VIDEOS   = IS_MANUAL ? 1 : 4;
    static final int MAX_VIDEOS   = IS_MANUAL ? 1 : 9;
    static final int DELAY_MIN_MS = IS_MANUAL ? 0 : 25_000;
    static final int DELAY_MAX_MS = IS_MANUAL ? 1 : 120_000;

    record PlatformConfig(int dailyMax, int perRunMax) {}

    static final Map<String, PlatformConfig> PLATFORM_LIMITS = Map.of(
        "youtube-short",  new PlatformConfig(3,  2),  // 3 shorts/day — API quota safe
        "youtube-video",  new PlatformConfig(2,  1),  // 2 regular videos/day — total 5 of 6 quota
        "instagram-reel", new PlatformConfig(3,  2),  // reels only — no long-form via Graph API
        "facebook-reel",  new PlatformConfig(3,  2),  // short-form reels
        "facebook-video", new PlatformConfig(2,  1),  // regular video post
        "dailymotion",    new PlatformConfig(12, 4),
        "bluesky",        new PlatformConfig(25, 7),
        "mastodon",       new PlatformConfig(15, 5)
    );

    // Maximum video duration (seconds) accepted per platform.
    // Short-form platforms reject anything over their limit.
    // Long-form platforms (youtube-video, facebook-video, dailymotion, mastodon) have no cap here;
    // Bluesky truncates at re-encode time (175s) so no pre-check needed.
    static final Map<String, Integer> PLATFORM_MAX_SECS = Map.of(
        "youtube-short",  60,
        "instagram-reel", 90,
        "facebook-reel",  60
    );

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

        YouTubeUploadService     youtube     = new YouTubeUploadService();
        MastodonUploadService    mastodon    = new MastodonUploadService(client, mapper);
        FacebookUploadService    facebook    = new FacebookUploadService(client, mapper);
        InstagramUploadService   instagram   = new InstagramUploadService(client, mapper);
        DailymotionUploadService dailymotion = new DailymotionUploadService(client, mapper);
        // TiktokUploadService      tiktok      = new TiktokUploadService(client, mapper);
        // RumbleUploadService      rumble      = new RumbleUploadService();
        BlueskyUploadService     bluesky     = new BlueskyUploadService(client, mapper);
        // LinkedInUploadService linkedin = new LinkedInUploadService();  // removed
        // OkRuUploadService     okru     = new OkRuUploadService(client, mapper);  // removed

        TrendingHashtagService   trending  = new TrendingHashtagService(client, mapper);
        MetadataHumanizerService humanizer = new MetadataHumanizerService(client, mapper);
        SimpleTracker            tracker   = new SimpleTracker(Path.of(AppConfig.UPLOAD_LOG), mapper);

        Map<String, UploadFn> uploaders = new LinkedHashMap<>();
        uploaders.put("youtube-short",  (p, t, d, h) -> youtube.uploadShort(p, t, d, h));
        uploaders.put("youtube-video",  (p, t, d, h) -> youtube.uploadVideo(p, t, d, h));
        uploaders.put("instagram-reel", (p, t, d, h) -> instagram.uploadReel(p, t, d, h));
        uploaders.put("facebook-reel",  (p, t, d, h) -> facebook.uploadReel(p, t, d, h));
        uploaders.put("facebook-video", (p, t, d, h) -> facebook.uploadVideo(p, t, d, h));
        uploaders.put("mastodon",    (p, t, d, h) -> mastodon.upload(p, t, d, h));
        uploaders.put("dailymotion", (p, t, d, h) -> dailymotion.upload(p, t, d, h));
        uploaders.put("bluesky",     (p, t, d, h) -> bluesky.upload(p, t, d, h));

        // Platforms explicitly requested by the dashboard manual run selector
        Set<String> forcePlatforms = new LinkedHashSet<>();
        String tprop = System.getProperty("target.platforms", "").trim();
        if (!tprop.isEmpty()) {
            for (String p : tprop.split(",")) {
                String pt = p.trim();
                if (!pt.isEmpty() && uploaders.containsKey(pt)) forcePlatforms.add(pt);
            }
            System.out.println("  Forced platforms: " + forcePlatforms);
        }

        if (FORCE_BUDGET) System.out.println("  ⚡ FORCE_BUDGET=true — daily limits bypassed");
        printDailyBudget(tracker);

        String trendingHashtags = trending.getTrendingHashtags();
        System.out.println("Trending: " + trendingHashtags + "\n");

        // ── Pool pre-flight ───────────────────────────────────────────────────
        System.out.println("  Pool check (eligible videos per platform):");
        for (String platform : uploaders.keySet()) {
            if (!forcePlatforms.isEmpty() && !forcePlatforms.contains(platform)) continue;
            int eligible = 0;
            int tooLarge = 0, tooLong = 0, alreadyUploaded = 0, prevFailed = 0, overBudget = 0;
            int remaining = FORCE_BUDGET ? Integer.MAX_VALUE
                    : Math.max(0, (PLATFORM_LIMITS.containsKey(platform) ? PLATFORM_LIMITS.get(platform).dailyMax() : 0) - tracker.countToday(platform));
            for (String src : List.of("bluesky", "dailymotion")) {
                if (platform.equals(src)) continue; // source exclusion
                Path meta = Path.of(AppConfig.VIRAL_REELS_DIR, src, "metadata.json");
                if (!Files.exists(meta)) continue;
                JsonNode videos = mapper.readTree(meta.toFile());
                for (JsonNode v : videos) {
                    String file = v.path("downloadedFile").asText("");
                    if (file.isEmpty()) continue;
                    Path vp = Path.of(AppConfig.VIRAL_REELS_DIR, src, file);
                    if (!Files.exists(vp)) continue;
                    if (tracker.isUploaded(file, platform)) { alreadyUploaded++; continue; }
                    if (!FORCE_BUDGET && tracker.countToday(platform) >= (PLATFORM_LIMITS.containsKey(platform) ? PLATFORM_LIMITS.get(platform).dailyMax() : 0)) { overBudget++; continue; }
                    if (tracker.hasFailed(file, platform)) { prevFailed++; continue; }
                    int dur = v.path("durationSeconds").asInt(0);
                    if (dur <= 0) dur = probeDuration(vp);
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
            String status = eligible == 0 ? "⚠ NONE" : eligible < remaining ? "⚠ SHORT" : "✓";
            System.out.printf("    %-16s %s  %d eligible / %s needed%s%n", platform, status, eligible, remainStr, issues);
        }
        System.out.println();

        Map<String, Integer> runCounts = new HashMap<>();
        int totalUploaded = 0;
        int totalVideosProcessed = 0;
        // per-platform tracking for final summary: platform -> list of "title" or "title: error"
        Map<String, List<String>> runSuccesses = new LinkedHashMap<>();
        Map<String, List<String>> runFailures  = new LinkedHashMap<>();

        for (String source : List.of("bluesky", "dailymotion", "reddit")) {
            // Manual / Force Run: stop after the first video across all sources
            if (IS_MANUAL && totalVideosProcessed >= 1) break;
            Path metaFile = Path.of(AppConfig.VIRAL_REELS_DIR, source, "metadata.json");
            if (!Files.exists(metaFile)) {
                System.out.println("[" + source + "] metadata.json not found — run the downloader first.");
                continue;
            }

            JsonNode videos = mapper.readTree(metaFile.toFile());
            if (!videos.isArray() || videos.isEmpty()) continue;

            List<JsonNode> ready = new ArrayList<>();
            for (JsonNode v : videos) {
                String file = v.path("downloadedFile").asText("");
                if (!file.isEmpty() && Files.exists(Path.of(AppConfig.VIRAL_REELS_DIR, source, file))) {
                    ready.add(v);
                }
            }

            if (ready.isEmpty()) {
                System.out.println("[" + source + "] No downloaded videos found.");
                continue;
            }

            Collections.shuffle(ready, rnd);
            int pickCount = MIN_VIDEOS + rnd.nextInt(MAX_VIDEOS - MIN_VIDEOS + 1);
            List<JsonNode> batch = ready.subList(0, Math.min(pickCount, ready.size()));
            System.out.println("[" + source.toUpperCase() + "] Processing " + batch.size() + " video(s)...");

            for (JsonNode video : batch) {
                String downloadedFile = video.path("downloadedFile").asText();
                Path   videoPath      = Path.of(AppConfig.VIRAL_REELS_DIR, source, downloadedFile);

                String origTitle = video.path("title").asText(video.path("postId").asText("video"));
                String origDesc  = video.path("description").asText(null);
                List<String> origTags = new ArrayList<>();
                for (JsonNode ht : video.path("hashtags")) origTags.add(ht.asText());

                // Determine actual video duration — use metadata if present, else probe file
                int durationSec = video.path("durationSeconds").asInt(0);
                if (durationSec <= 0) durationSec = probeDuration(videoPath);

                System.out.println("\n  File:           " + downloadedFile);
                System.out.println("  Duration:       " + (durationSec > 0 ? durationSec + "s" : "unknown"));
                System.out.println("  Original title: " + origTitle);

                HumanizedMeta meta = humanizer.humanize(origTitle, origDesc, origTags, trendingHashtags);
                System.out.println("  Humanized:      " + meta.title());

                // If specific platforms were selected, restrict to only those; otherwise use all
                List<String> candidates = forcePlatforms.isEmpty()
                        ? new ArrayList<>(uploaders.keySet())
                        : new ArrayList<>(forcePlatforms);
                candidates.remove(source);
                candidates.removeIf(p -> tracker.isUploaded(downloadedFile, p));

                // File size — used for platform-specific size limits
                long fileSizeBytes = videoPath.toFile().length();

                // Duration filtering: remove short-form platforms if video is too long
                // If duration is unknown (0) we allow all platforms — Bluesky clips are always short
                if (durationSec > 0) {
                    final int dur = durationSec;
                    candidates.removeIf(p -> {
                        Integer maxSec = PLATFORM_MAX_SECS.get(p);
                        return maxSec != null && dur > maxSec;
                    });
                    long removedShort = PLATFORM_MAX_SECS.entrySet().stream()
                        .filter(e -> dur > e.getValue()).count();
                    if (removedShort > 0)
                        System.out.println("  Skipping " + removedShort + " short-form platform(s) — video is " + dur + "s");
                }

                // Mastodon: skip if file > 95 MB
                if (candidates.contains("mastodon") && fileSizeBytes > 95L * 1024 * 1024) {
                    candidates.remove("mastodon");
                    System.out.println("  Skipping mastodon — file is " + (fileSizeBytes / 1024 / 1024) + " MB (> 95 MB limit)");
                }

                // Bluesky: skip if this file has already failed on Bluesky before
                if (candidates.contains("bluesky") && tracker.hasFailed(downloadedFile, "bluesky")) {
                    candidates.remove("bluesky");
                    System.out.println("  Skipping bluesky — previously failed for this video");
                }
                candidates.removeIf(p -> {
                    // Manual and Force Run: max 1 upload per platform per run
                    if (IS_MANUAL || FORCE_BUDGET) return runCounts.getOrDefault(p, 0) >= 1;
                    PlatformConfig cfg = PLATFORM_LIMITS.get(p);
                    if (cfg == null) return false;
                    if (tracker.countToday(p) >= cfg.dailyMax()) return true;   // hard daily ceiling
                    return runCounts.getOrDefault(p, 0) >= cfg.perRunMax();
                });

                if (candidates.isEmpty()) {
                    System.out.println("  No available platforms (all capped or uploaded), skipping.");
                    continue;
                }

                Collections.shuffle(candidates, rnd);
                System.out.println("  Platforms available: " + candidates);

                for (String platform : candidates) {
                    // Re-check: a previous upload in this loop may have marked a sibling as uploaded
                    if (tracker.isUploaded(downloadedFile, platform)) continue;

                    int delaySec = (DELAY_MIN_MS + rnd.nextInt(DELAY_MAX_MS - DELAY_MIN_MS)) / 1000;
                    System.out.printf("  [%s] waiting %ds...%n", platform, delaySec);
                    Thread.sleep((long) delaySec * 1000);

                    try {
                        String url = uploaders.get(platform).upload(videoPath, meta.title(), meta.description(), meta.hashtags());
                        tracker.markUploaded(downloadedFile, platform, meta.title(), meta.description(), meta.hashtags(), url);
                        runCounts.merge(platform, 1, Integer::sum);
                        runSuccesses.computeIfAbsent(platform, k -> new ArrayList<>()).add(meta.title());
                        System.out.println("  [OK]   " + platform + " -> " + url);
                        totalUploaded++;
                    } catch (Exception e) {
                        String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                        runFailures.computeIfAbsent(platform, k -> new ArrayList<>()).add(meta.title() + " — " + errMsg);
                        System.out.println("  [FAIL] " + platform + ": " + errMsg);
                        try { tracker.markFailed(downloadedFile, platform, meta.title(), errMsg); } catch (Exception ignored) {}
                    }

                    PlatformConfig cfg = PLATFORM_LIMITS.get(platform);
                    if (!IS_MANUAL && cfg != null && runCounts.getOrDefault(platform, 0) >= cfg.perRunMax()) {
                        break;
                    }
                }
                totalVideosProcessed++;
            }
        }

        int totalFailed = runFailures.values().stream().mapToInt(List::size).sum();
        System.out.println("\n" + "=".repeat(60));
        System.out.println("  Done. " + totalUploaded + " succeeded · " + totalFailed + " failed");

        // Per-platform summary
        Set<String> allPlatforms = new LinkedHashSet<>();
        allPlatforms.addAll(runSuccesses.keySet());
        allPlatforms.addAll(runFailures.keySet());
        if (!allPlatforms.isEmpty()) {
            System.out.println("\n  This run:");
            for (String p : allPlatforms) {
                List<String> ok  = runSuccesses.getOrDefault(p, List.of());
                List<String> bad = runFailures.getOrDefault(p, List.of());
                if (!ok.isEmpty()) {
                    for (String title : ok)
                        System.out.printf("    [OK]   %-16s %s%n", p, title);
                }
                if (!bad.isEmpty()) {
                    for (String entry : bad)
                        System.out.printf("    [FAIL] %-16s %s%n", p, entry);
                }
            }
        }

        printDailyBudget(tracker);
        System.out.println("  " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        System.out.println("=".repeat(60));
    }

    /** Probe actual video duration with ffprobe; returns 0 on failure. */
    private static int probeDuration(Path videoPath) {
        try {
            String ffprobe = resolveBin("ffprobe");
            ProcessBuilder pb = new ProcessBuilder(ffprobe,
                "-v", "error", "-show_entries", "format=duration",
                "-of", "default=noprint_wrappers=1:nokey=1",
                videoPath.toAbsolutePath().toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes()).trim();
            p.waitFor();
            return (int) Double.parseDouble(out);
        } catch (Exception e) {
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

    private static void printDailyBudget(SimpleTracker tracker) {
        System.out.println("\n  Daily budget:");
        PLATFORM_LIMITS.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(e -> {
                int used = tracker.countToday(e.getKey());
                int max  = e.getValue().dailyMax();
                String bar = "[" + "#".repeat(used) + ".".repeat(Math.max(0, max - used)) + "]";
                System.out.printf("    %-12s %s %d/%d%n", e.getKey(), bar, used, max);
            });
        System.out.println();
    }

    // ── Upload tracker ────────────────────────────────────────────────────
    static class SimpleTracker {
        private final Path       logFile;
        private final ObjectMapper mapper;
        private ObjectNode       log;
        private final String     today = LocalDate.now().toString();

        SimpleTracker(Path logFile, ObjectMapper mapper) throws Exception {
            this.logFile = logFile;
            this.mapper  = mapper;
            Files.createDirectories(logFile.getParent());
            this.log = Files.exists(logFile)
                    ? (ObjectNode) mapper.readTree(logFile.toFile())
                    : mapper.createObjectNode();
            if (!log.has("uploads"))  log.set("uploads",  mapper.createObjectNode());
            if (!log.has("daily"))    log.set("daily",    mapper.createObjectNode());
            if (!log.has("failures")) log.set("failures", mapper.createObjectNode());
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
        private static final Map<String, Set<String>> EXCLUSIVE = Map.of(
            "youtube-short",  Set.of("youtube-video", "youtube"),
            "youtube-video",  Set.of("youtube-short", "youtube"),
            "facebook-reel",  Set.of("facebook-video", "facebook"),
            "facebook-video", Set.of("facebook-reel",  "facebook")
        );

        boolean isUploaded(String videoFile, String platform) {
            JsonNode uploads = log.path("uploads").path(videoFile);
            if (!uploads.isArray()) return false;
            String legacy = LEGACY.get(platform);
            Set<String> exclusives = EXCLUSIVE.getOrDefault(platform, Set.of());
            for (JsonNode n : uploads) {
                String p = n.isTextual() ? n.asText() : n.path("platform").asText();
                if (p.equals(platform))                 return true;  // exact match
                if (legacy != null && p.equals(legacy)) return true;  // legacy name match
                if (exclusives.contains(p))             return true;  // sibling on same channel — skip
            }
            return false;
        }

        int countToday(String platform) {
            return log.path("daily").path(today).path(platform).asInt(0);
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

        void markUploaded(String videoFile, String platform, String title, String description, String hashtags, String url) throws Exception {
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

            ObjectNode daily = (ObjectNode) log.get("daily");
            if (!daily.has(today)) daily.set(today, mapper.createObjectNode());
            ObjectNode dayNode = (ObjectNode) daily.get(today);
            dayNode.put(platform, dayNode.path(platform).asInt(0) + 1);

            mapper.writerWithDefaultPrettyPrinter().writeValue(logFile.toFile(), log);
        }
    }
}
