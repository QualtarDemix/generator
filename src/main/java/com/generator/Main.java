package com.generator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import com.generator.download.BlueskyApiService;
import com.generator.download.DailymotionApiService;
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
     * Download latest viral videos from Bluesky and Dailymotion into ./media/viral-reels/.
     * Called by the orchestrator shell script before running OrchestratorMain.
     */
    public static void downloadViral() throws Exception {
        // Clean up videos older than 2 days first
        cleanOldVideos();

        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(java.time.Duration.ofSeconds(30))
                .readTimeout(java.time.Duration.ofMinutes(2))
                .build();
        ObjectMapper mapper = new ObjectMapper();
        MediaDownloadService downloader = new MediaDownloadService();

        System.out.println("=== Downloading Bluesky viral videos ===");
        BlueskyApiService bluesky = new BlueskyApiService(client, mapper);
        List<VideoPost> bskyVideos = bluesky.getTop10ViralVideos();
        downloader.downloadVideos(bskyVideos, "bluesky");

        System.out.println("\n=== Downloading Dailymotion trending videos ===");
        DailymotionApiService dm = new DailymotionApiService(client, mapper);
        List<VideoPost> dmVideos = dm.getTop10TrendingVideos();
        downloader.downloadVideos(dmVideos, "dailymotion");

        System.out.println("\nDownload complete.");
    }

    private static void cleanOldVideos() {
        java.time.Instant cutoff = java.time.Instant.now().minus(2, java.time.temporal.ChronoUnit.DAYS);
        int deleted = 0;
        for (String source : java.util.List.of("bluesky", "dailymotion")) {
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
