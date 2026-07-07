package com.generator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import com.generator.download.MediaDownloadService;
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
        // MastodonUploadService  mastodonUploader = new MastodonUploadService(client, mapper); // disabled — near-zero Indian audience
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

        // Mastodon upload disabled — near-zero Indian audience, wasted bandwidth

        System.out.println("\nDONE!");
        System.out.println("   Video:    " + finalPath);
        System.out.println("   Metadata: " + workDir.resolve("metadata.txt"));
    }

    /**
     * TikTok-only download pipeline:
     *  1. Search 4 viral Indian niches (bhojpuri, haryanvi, cricket, viral) — metadata only, no download yet
     *  2. Skip any video already on disk (by postId)
     *  3. Pick the top 10 by views across all queries combined
     *  4. Download those 10
     */
    public static void downloadViral() throws Exception {
        cleanOldVideos();

        ObjectMapper mapper   = new ObjectMapper();
        MediaDownloadService downloader = new MediaDownloadService();
        okhttp3.OkHttpClient http = new okhttp3.OkHttpClient.Builder()
                .connectTimeout(java.time.Duration.ofSeconds(15))
                .readTimeout(java.time.Duration.ofSeconds(30))
                .build();

        // ── TikTok ────────────────────────────────────────────────────────
        System.out.println("\n=== [1/3] Fetching TikTok candidates ===");
        List<VideoPost> tikTokCandidates = new com.generator.download.TikTokApiService(mapper)
                .getTrendingVideos(120);
        System.out.println("TikTok total candidates: " + tikTokCandidates.size());

        java.util.Set<String> knownTikTok = loadKnownPostIds("tiktok");
        List<VideoPost> freshTikTok = new java.util.ArrayList<>();
        int skippedTikTok = 0;
        for (VideoPost v : tikTokCandidates) {
            if (knownTikTok.contains(v.getPostId())) skippedTikTok++;
            else freshTikTok.add(v);
        }
        System.out.println("TikTok — already on disk: " + skippedTikTok + " | new: " + freshTikTok.size());

        // ── Dailymotion ───────────────────────────────────────────────────
        System.out.println("\n=== [2/3] Fetching Dailymotion candidates ===");
        List<VideoPost> dmCandidates = new com.generator.download.DailymotionApiService(http, mapper)
                .getTrendingVideos(60);
        System.out.println("Dailymotion total candidates: " + dmCandidates.size());

        java.util.Set<String> knownDM = loadKnownPostIds("dailymotion");
        List<VideoPost> freshDM = new java.util.ArrayList<>();
        int skippedDM = 0;
        for (VideoPost v : dmCandidates) {
            if (knownDM.contains(v.getPostId())) skippedDM++;
            else freshDM.add(v);
        }
        System.out.println("Dailymotion — already on disk: " + skippedDM + " | new: " + freshDM.size());

        // ── Drop trending-keyword candidates that match no worker niche ───
        // yt_trending / trending_today / trending_week keywords can inject off-niche
        // topics (e.g. "Anirudh Ravichander", "One Name") that no worker can ever claim.
        // Fixed-keyword videos always pass; only trending ones are filtered.
        freshTikTok = filterNicheMatchedCandidates(freshTikTok);
        freshDM     = filterNicheMatchedCandidates(freshDM);
        System.out.println("After niche filter — TikTok: " + freshTikTok.size() + " | Dailymotion: " + freshDM.size());

        // ── Pick top N from each source (already sorted by views) ────────
        // TikTok: 15 — primary source, fast Playwright download
        // Dailymotion: 10 — secondary source, REST API + yt-dlp
        // Total: 25 videos → covers 3 workers × 5 each + buffer for each niche
        int maxTikTok = 15;
        int maxDM     = 10;
        List<VideoPost> toDownloadTikTok = freshTikTok.subList(0, Math.min(freshTikTok.size(), maxTikTok));
        List<VideoPost> toDownloadDM     = freshDM.subList(0, Math.min(freshDM.size(), maxDM));

        System.out.println("\n=== [3/3] Download queue ===");
        System.out.println("TikTok → " + toDownloadTikTok.size() + " videos");
        printQueue(toDownloadTikTok);
        System.out.println("Dailymotion → " + toDownloadDM.size() + " videos");
        printQueue(toDownloadDM);

        System.out.println("\n=== [4/4] Downloading ===");
        if (!toDownloadTikTok.isEmpty()) downloader.downloadVideos(toDownloadTikTok, "tiktok");
        if (!toDownloadDM.isEmpty())     downloader.downloadVideos(toDownloadDM, "dailymotion");

        System.out.println("\nDownload complete — "
                + toDownloadTikTok.size() + " TikTok + " + toDownloadDM.size() + " Dailymotion.");
    }

    private static void printQueue(List<VideoPost> list) {
        for (int i = 0; i < list.size(); i++) {
            VideoPost v = list.get(i);
            long views = v.getViews();
            String vStr = views >= 1_000_000 ? String.format("%.1fM", views / 1_000_000.0)
                        : views >= 1_000      ? String.format("%.0fK", views / 1_000.0)
                        : String.valueOf(views);
            String text = v.getText() != null && v.getText().length() > 55
                    ? v.getText().substring(0, 55) + "…" : v.getText() != null ? v.getText() : "";
            System.out.printf("  %2d. [%s views] @%s — %s%n", i + 1, vStr, v.getAuthorHandle(), text);
        }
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
        for (String src : java.util.List.of("dailymotion", "tiktok", "instagram")) {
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

    /**
     * Keeps only candidates that match at least one worker niche.
     * Fixed-keyword videos (type = "fixed") always pass through.
     * Trending videos (yt_trending / trending_today / trending_week) are kept only if their
     * discoveredVia keyword contains at least one term from NICHE_KEYWORDS — preventing
     * off-niche topics (e.g. "Anirudh Ravichander", "One Name") from polluting the pool.
     */
    private static List<com.generator.model.VideoPost> filterNicheMatchedCandidates(
            List<com.generator.model.VideoPost> candidates) {
        // Flat set of all niche keywords for O(1) lookup
        java.util.Set<String> allNicheKeywords = new java.util.HashSet<>();
        for (java.util.List<String> kws : com.generator.config.AppConfig.NICHE_KEYWORDS.values())
            for (String kw : kws)
                allNicheKeywords.add(kw.toLowerCase());

        List<com.generator.model.VideoPost> result = new java.util.ArrayList<>();
        for (com.generator.model.VideoPost v : candidates) {
            String via = v.getDiscoveredVia() != null ? v.getDiscoveredVia().toLowerCase() : "";
            // Fixed-keyword videos always kept (already niche-targeted at query time)
            if (via.contains("[fixed]")) {
                result.add(v);
                continue;
            }
            // Trending videos: keep only if any niche keyword appears in discoveredVia
            boolean matched = false;
            for (String kw : allNicheKeywords) {
                if (via.contains(kw)) {
                    matched = true;
                    break;
                }
            }
            if (matched) result.add(v);
            else System.out.println("[NicheFilter] Dropped off-niche candidate: " + v.getDiscoveredVia()
                    + " — " + v.getText());
        }
        return result;
    }

    /**
     * Deletes MP4 + thumbnail files older than 2 days, using downloadedAt from metadata.json.
     * Metadata records are kept intact so the dashboard shows history and re-downloads are skipped.
     * Public so AccountWorker can call it unconditionally each run (independent of the download gate).
     */
    public static void cleanOldVideos() {
        java.time.Instant cutoff = java.time.Instant.now().minus(2, java.time.temporal.ChronoUnit.DAYS);
        int deleted = 0;
        com.fasterxml.jackson.databind.ObjectMapper m = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String source : java.util.List.of("tiktok", "instagram", "dailymotion")) {
            java.nio.file.Path dir = java.nio.file.Path.of(com.generator.config.AppConfig.VIRAL_REELS_DIR, source);
            java.nio.file.Path metaFile = dir.resolve("metadata.json");
            if (!java.nio.file.Files.exists(metaFile)) continue;
            try {
                com.fasterxml.jackson.databind.JsonNode entries = m.readTree(metaFile.toFile());
                if (!entries.isArray()) continue;
                for (com.fasterxml.jackson.databind.JsonNode v : entries) {
                    String downloadedAt = v.path("downloadedAt").asText("");
                    if (downloadedAt.isEmpty()) continue;
                    try {
                        java.time.Instant ts = java.time.Instant.parse(downloadedAt);
                        if (ts.isAfter(cutoff)) continue; // still fresh
                    } catch (Exception ignored) { continue; }

                    // Delete MP4
                    String file = v.path("downloadedFile").asText("");
                    if (!file.isEmpty()) {
                        java.nio.file.Path mp4 = dir.resolve(file);
                        if (java.nio.file.Files.deleteIfExists(mp4)) {
                            System.out.println("[Cleanup] Deleted: " + source + "/" + file);
                            deleted++;
                        }
                    }
                    // Delete thumbnail
                    String thumb = v.path("thumbnailUrl").asText("");
                    if (!thumb.isEmpty() && !thumb.startsWith("http")) {
                        java.nio.file.Files.deleteIfExists(dir.resolve(thumb));
                    }
                    // Also try postId_thumb.jpg pattern
                    String postId = v.path("postId").asText("");
                    if (!postId.isEmpty()) {
                        java.nio.file.Files.deleteIfExists(dir.resolve(postId + "_thumb.jpg"));
                    }
                }
            } catch (Exception e) {
                System.out.println("[Cleanup] Error processing " + source + ": " + e.getMessage());
            }
        }
        System.out.println("[Cleanup] Removed " + deleted + " video file(s) older than 2 days (metadata kept).");
    }
}
