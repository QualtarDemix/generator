package com.generator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import com.generator.download.BlueskyApiService;
import com.generator.download.DailymotionApiService;
import com.generator.download.MediaDownloadService;
import com.generator.download.RedditApiService;
import com.generator.download.TwitchApiService;
import com.generator.model.ShortScript;
import com.generator.model.VideoPost;
import com.generator.service.*;
import com.generator.upload.*;
import com.generator.util.FileUtil;
import com.generator.util.UploadTracker;
import okhttp3.OkHttpClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Random;

/**
 * Main entry point — generates original YouTube Shorts from scratch.
 * For the viral repost pipeline, use OrchestratorMain instead.
 *
 * Run: java -cp target/generator-fat.jar com.generator.Main
 */
public class Main {

    public static void main(String[] args) throws Exception {
        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(java.time.Duration.ofSeconds(30))
                .readTimeout(java.time.Duration.ofSeconds(60))
                .build();

        ObjectMapper mapper = new ObjectMapper();

        // ── Services ───────────────────────────────────────────────────────
        ScriptGeneratorService scriptGenerator = new ScriptGeneratorService(client, mapper);
        VoiceoverService       voiceoverService = new VoiceoverService();
        VideoDownloadService   videoDownloader  = new VideoDownloadService(client, mapper);
        VideoAssemblyService   videoAssembler   = new VideoAssemblyService(mapper);
        TrendingHashtagService trendingHashtags = new TrendingHashtagService(client, mapper);

        YouTubeUploadService   youtubeUploader  = new YouTubeUploadService();
        MastodonUploadService  mastodonUploader = new MastodonUploadService(client, mapper);
        // FacebookUploadService  facebookUploader  = new FacebookUploadService(client, mapper);
        // InstagramUploadService instagramUploader = new InstagramUploadService(client, mapper);

        // ── Setup output directory ─────────────────────────────────────────
        Path outputDir = Path.of(AppConfig.SHORTS_OUTPUT);
        Files.createDirectories(outputDir);

        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        Path workDir = outputDir.resolve(timestamp);
        Files.createDirectories(workDir);

        // ── Pick a random topic ────────────────────────────────────────────
        List<String> topics = AppConfig.TOPIC_POOL;
        String topic = topics.get(new Random().nextInt(topics.size()));

        // 1. Generate script
        ShortScript shortScript = scriptGenerator.generate(topic);

        // 2. Save metadata
        FileUtil.writeMetadata(workDir, shortScript.getTitle(), shortScript.getScript());

        // 3. Generate voiceover
        Path audioPath = workDir.resolve("voiceover.mp3");
        voiceoverService.generate(shortScript.getScript(), audioPath);

        // 4. Download background video
        Path videoPath = workDir.resolve("background.mp4");
        boolean downloaded = videoDownloader.download(shortScript.getPexelsQuery(), videoPath);

        // 5. Assemble final Short
        Path finalPath = outputDir.resolve("SHORT_" + timestamp + ".mp4");
        videoAssembler.assemble(videoPath, audioPath, finalPath, downloaded);

        UploadTracker tracker = new UploadTracker(mapper);
        Random rnd = new Random();
        String hashtags = trendingHashtags.getTrendingHashtags();
        System.out.println("Using hashtags: " + hashtags);

        // 6. Upload to YouTube
        try {
            if (tracker.isUploaded(finalPath, "youtube")) {
                System.out.println("   YouTube:  already uploaded, skipping");
            } else {
                Thread.sleep(8000 + rnd.nextInt(12000));
                String youtubeUrl = youtubeUploader.upload(finalPath, shortScript.getTitle(), shortScript.getScript(), hashtags);
                tracker.markUploaded(finalPath, "youtube");
                System.out.println("   YouTube:  " + youtubeUrl);
            }
        } catch (Exception e) {
            System.out.println("YouTube upload failed: " + e.getMessage());
        }

        // 7. Upload to Mastodon
        try {
            if (tracker.isUploaded(finalPath, "mastodon")) {
                System.out.println("   Mastodon: already uploaded, skipping");
            } else {
                Thread.sleep(8000 + rnd.nextInt(12000));
                String mastodonUrl = mastodonUploader.upload(finalPath, shortScript.getTitle(), shortScript.getScript(), hashtags);
                tracker.markUploaded(finalPath, "mastodon");
                System.out.println("   Mastodon: " + mastodonUrl);
            }
        } catch (Exception e) {
            System.out.println("Mastodon upload failed: " + e.getMessage());
        }

        System.out.println("\nDONE!");
        System.out.println("   Video:    " + finalPath);
        System.out.println("   Metadata: " + workDir.resolve("metadata.txt"));
    }

    /**
     * Download viral videos into ./media/viral-reels/ — only what the pool actually needs.
     *
     * Logic:
     *   For each source (bluesky, dailymotion) we check every target platform's remaining daily
     *   budget vs how many source-videos are already available in the pool for that target.
     *   We only fetch the shortfall — exactly enough to fill the day's remaining budget.
     *   Existing files are never re-downloaded (stable filenames preserve upload history).
     */
    public static void downloadViral() throws Exception {
        cleanOldVideos();

        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(java.time.Duration.ofSeconds(30))
                .readTimeout(java.time.Duration.ofMinutes(2))
                .build();
        ObjectMapper mapper = new ObjectMapper();
        MediaDownloadService downloader = new MediaDownloadService();

        // Must stay in sync with OrchestratorMain.PLATFORM_LIMITS
        java.util.Map<String, Integer> dailyLimits = java.util.Map.of(
            "youtube-short", 3, "youtube-video", 2,
            "instagram-reel", 3, "facebook-reel", 3, "facebook-video", 2,
            "dailymotion", 12, "bluesky", 8, "mastodon", 6
        );

        com.fasterxml.jackson.databind.JsonNode uploadLog = readUploadLog(mapper);
        String today = java.time.LocalDate.now().toString();

        // Seed with normalized titles from the full pool (both sources) so we
        // never download a video whose title is too similar to one already on disk.
        // Updated as each new video is accepted, to catch duplicates within the same
        // download run (e.g. the same clip re-posted under a slightly different title).
        java.util.Set<String> seenTitles = loadExistingNormalizedTitles();

        for (String source : java.util.List.of("bluesky", "dailymotion", "reddit", "twitch", "twitter")) {
            int maxNeeded = 0;
            String bottleneck = "";

            for (java.util.Map.Entry<String, Integer> e : dailyLimits.entrySet()) {
                String target = e.getKey();
                if (target.equals(source)) continue;
                int remaining = Math.max(0, e.getValue()
                        - uploadLog.path("daily").path(today).path(target).asInt(0));
                if (remaining == 0) continue;
                int available = countAvailable(mapper, source, target);
                int gap = Math.max(0, remaining - available);
                if (gap > maxNeeded) { maxNeeded = gap; bottleneck = target + "(" + gap + " short)"; }
            }

            if (maxNeeded == 0) {
                System.out.println("[Pool] " + source + " pool sufficient — skipping download.");
                continue;
            }

            System.out.println("[Pool] " + source + " needs " + maxNeeded + " more videos — bottleneck: " + bottleneck);

            java.util.Set<String> knownIds = loadKnownPostIds(source);

            List<VideoPost> candidates;
            if ("bluesky".equals(source)) {
                candidates = new BlueskyApiService(client, mapper)
                        .getViralVideos(knownIds.size() + maxNeeded * 3 + 20);
            } else if ("reddit".equals(source)) {
                candidates = new RedditApiService(client, mapper)
                        .getTrendingVideos(Math.min(100, knownIds.size() + maxNeeded * 3 + 20));
            } else if ("twitch".equals(source)) {
                candidates = new TwitchApiService(client, mapper)
                        .getTrendingVideos(Math.min(100, knownIds.size() + maxNeeded * 3 + 20));
            } else if ("twitter".equals(source)) {
                candidates = new com.generator.download.TwitterApiService(client, mapper)
                        .getTrendingVideos(Math.min(100, knownIds.size() + maxNeeded * 3 + 20));
            } else {
                candidates = new DailymotionApiService(client, mapper)
                        .getTrendingVideos(Math.min(100, knownIds.size() + maxNeeded * 3 + 20));
            }

            List<VideoPost> fresh = new java.util.ArrayList<>();
            for (VideoPost v : candidates) {
                if (fresh.size() >= maxNeeded) break;
                if (knownIds.contains(v.getPostId())) continue;
                if (isTitleDuplicate(v.getText(), seenTitles)) {
                    System.out.println("  [dedup] Skipping similar: " + v.getText());
                    continue;
                }
                fresh.add(v);
                seenTitles.add(normalizeTitle(v.getText())); // block near-dupes in same run
            }

            System.out.println("=== Downloading " + fresh.size() + " new " + source + " video(s) ===");
            if (!fresh.isEmpty()) downloader.downloadVideos(fresh, source);
        }

        System.out.println("\nDownload complete.");
    }

    /** Count videos from sourceFolder whose file is on disk and not yet uploaded to targetPlatform. */
    private static int countAvailable(ObjectMapper mapper, String sourceFolder, String targetPlatform) {
        java.nio.file.Path metaPath = java.nio.file.Path.of(com.generator.config.AppConfig.VIRAL_REELS_DIR, sourceFolder, "metadata.json");
        if (!java.nio.file.Files.exists(metaPath)) return 0;
        com.fasterxml.jackson.databind.JsonNode uploads = readUploadLog(mapper).path("uploads");
        int count = 0;
        try {
            com.fasterxml.jackson.databind.JsonNode videos = mapper.readTree(metaPath.toFile());
            for (com.fasterxml.jackson.databind.JsonNode v : videos) {
                String file = v.path("downloadedFile").asText("");
                if (file.isEmpty()) continue;
                if (!java.nio.file.Files.exists(
                        java.nio.file.Path.of(com.generator.config.AppConfig.VIRAL_REELS_DIR, sourceFolder, file))) continue;
                boolean uploaded = false;
                com.fasterxml.jackson.databind.JsonNode entries = uploads.path(file);
                if (entries.isArray()) {
                    for (com.fasterxml.jackson.databind.JsonNode u : entries) {
                        String p = u.isTextual() ? u.asText() : u.path("platform").asText();
                        if (targetPlatform.equals(p)) { uploaded = true; break; }
                    }
                }
                if (!uploaded) count++;
            }
        } catch (Exception ignored) {}
        return count;
    }

    /** Read the upload log JSON (returns empty node if missing or unreadable). */
    private static com.fasterxml.jackson.databind.JsonNode readUploadLog(ObjectMapper mapper) {
        try {
            java.nio.file.Path p = java.nio.file.Path.of(com.generator.config.AppConfig.UPLOAD_LOG);
            if (java.nio.file.Files.exists(p)) return mapper.readTree(p.toFile());
        } catch (Exception ignored) {}
        return mapper.createObjectNode();
    }

    /**
     * Return postIds for videos whose file currently exists on disk.
     * Re-deleted files are NOT in this set so they can be re-downloaded.
     */
    private static java.util.Set<String> loadKnownPostIds(String sourceFolder) {
        java.nio.file.Path metaPath = java.nio.file.Path.of(com.generator.config.AppConfig.VIRAL_REELS_DIR, sourceFolder, "metadata.json");
        java.nio.file.Path dir      = java.nio.file.Path.of(com.generator.config.AppConfig.VIRAL_REELS_DIR, sourceFolder);
        if (!java.nio.file.Files.exists(metaPath)) return new java.util.HashSet<>();
        try {
            com.fasterxml.jackson.databind.JsonNode arr = new ObjectMapper().readTree(metaPath.toFile());
            java.util.Set<String> ids = new java.util.HashSet<>();
            for (com.fasterxml.jackson.databind.JsonNode v : arr) {
                String id   = v.path("postId").asText("");
                String file = v.path("downloadedFile").asText("");
                if (!id.isEmpty() && !file.isEmpty() && dir.resolve(file).toFile().exists()) {
                    ids.add(id);
                }
            }
            return ids;
        } catch (Exception e) { return new java.util.HashSet<>(); }
    }

    /** Normalized titles of all videos currently in the pool (both sources). */
    private static java.util.Set<String> loadExistingNormalizedTitles() {
        java.util.Set<String> titles = new java.util.HashSet<>();
        for (String src : java.util.List.of("bluesky", "dailymotion", "reddit", "twitch")) {
            java.nio.file.Path p = java.nio.file.Path.of(com.generator.config.AppConfig.VIRAL_REELS_DIR, src, "metadata.json");
            if (!java.nio.file.Files.exists(p)) continue;
            try {
                com.fasterxml.jackson.databind.JsonNode arr = new ObjectMapper().readTree(p.toFile());
                for (com.fasterxml.jackson.databind.JsonNode v : arr) {
                    String t = normalizeTitle(v.path("title").asText(""));
                    if (!t.isEmpty()) titles.add(t);
                }
            } catch (Exception ignored) {}
        }
        return titles;
    }

    private static String normalizeTitle(String title) {
        if (title == null || title.isBlank()) return "";
        return title.toLowerCase()
                .replaceAll("[^a-z0-9\\s]", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /**
     * Returns true if {@code title} is too similar to any title already in {@code existing}.
     * Exact match on normalized form, or Jaccard word-set similarity >= 0.7.
     */
    private static boolean isTitleDuplicate(String title, java.util.Set<String> existing) {
        String norm = normalizeTitle(title);
        if (norm.isEmpty()) return false;
        if (existing.contains(norm)) return true;
        java.util.Set<String> newWords = new java.util.HashSet<>(java.util.Arrays.asList(norm.split(" ")));
        newWords.remove("");
        if (newWords.size() < 3) return false; // too short to compare meaningfully
        for (String ex : existing) {
            java.util.Set<String> exWords = new java.util.HashSet<>(java.util.Arrays.asList(ex.split(" ")));
            exWords.remove("");
            if (exWords.size() < 3) continue;
            java.util.Set<String> intersection = new java.util.HashSet<>(newWords);
            intersection.retainAll(exWords);
            java.util.Set<String> union = new java.util.HashSet<>(newWords);
            union.addAll(exWords);
            if ((double) intersection.size() / union.size() >= 0.7) return true;
        }
        return false;
    }

    private static void cleanOldVideos() {
        java.time.Instant cutoff = java.time.Instant.now().minus(2, java.time.temporal.ChronoUnit.DAYS);
        int deleted = 0;
        for (String source : java.util.List.of("bluesky", "dailymotion", "reddit", "twitch", "twitter")) {
            java.nio.file.Path dir = java.nio.file.Path.of(com.generator.config.AppConfig.VIRAL_REELS_DIR, source);
            if (!java.nio.file.Files.exists(dir)) continue;
            try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(dir)) {
                for (java.nio.file.Path f : files.toList()) {
                    if (!f.getFileName().toString().endsWith(".mp4")) continue;
                    try {
                        java.nio.file.attribute.BasicFileAttributes attrs =
                            java.nio.file.Files.readAttributes(f, java.nio.file.attribute.BasicFileAttributes.class);
                        if (attrs.lastModifiedTime().toInstant().isBefore(cutoff)) {
                            java.nio.file.Files.delete(f);
                            System.out.println("[Cleanup] Deleted old video: " + f.getFileName());
                            deleted++;
                        }
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
        }
        if (deleted > 0) System.out.println("[Cleanup] Removed " + deleted + " video(s) older than 2 days.");
    }
}
