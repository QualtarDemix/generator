package com.generator.download;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.generator.config.AppConfig;
import com.generator.model.VideoPost;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class MediaDownloadService {

    private final ObjectMapper objectMapper = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public void downloadVideos(List<VideoPost> videos, String platformFolder) throws IOException {
        Path dir = Paths.get(AppConfig.VIRAL_REELS_DIR, platformFolder);
        Files.createDirectories(dir);

        Map<String, ObjectNode> existingByPostId = loadExistingMetadata(dir);

        int newIndex = existingByPostId.size();
        for (int i = 0; i < videos.size(); i++) {
            VideoPost v = videos.get(i);

            // Reuse the historical filename for known postIds — preserves upload-log history
            // across re-downloads (e.g. after the 2-day file cleanup).
            ObjectNode existing = existingByPostId.get(v.getPostId());
            String filename;
            if (existing != null && !existing.path("downloadedFile").asText("").isEmpty()) {
                filename = existing.path("downloadedFile").asText();
            } else {
                filename = String.format("%02d_%s_%s.mp4", newIndex + i + 1,
                        v.getAuthorHandle().replace(".", "_"), v.getPostId());
            }
            Path dest = dir.resolve(filename);

            // Skip if file is already on disk
            if (dest.toFile().exists()) {
                System.out.printf("  Skipping #%d: %s (already have %s)%n", i + 1, v.getPostId(), filename);
                v.setDownloadedFile(filename);
                v.setDownloadedAt(existing != null
                        ? existing.path("downloadedAt").asText(Instant.now().toString())
                        : Instant.now().toString());
                // Download thumbnail if still missing — fresh CDN URL available from search result
                String thumbFile = v.getPostId() + "_thumb.jpg";
                Path thumbPath = dir.resolve(thumbFile);
                if (thumbPath.toFile().exists()) {
                    v.setThumbnailUrl(thumbFile); // already on disk
                } else if (v.getThumbnailUrl() != null && v.getThumbnailUrl().startsWith("http")) {
                    if (downloadThumbnail(v.getThumbnailUrl(), thumbPath)) {
                        v.setThumbnailUrl(thumbFile);
                    } else {
                        // Fall back to existing metadata value if any
                        String existingThumb = existing != null ? existing.path("thumbnailUrl").asText("") : "";
                        v.setThumbnailUrl(existingThumb.isEmpty() ? null : existingThumb);
                    }
                } else if (existing != null) {
                    String existingThumb = existing.path("thumbnailUrl").asText("");
                    v.setThumbnailUrl(existingThumb.isEmpty() ? null : existingThumb);
                }
                continue;
            }

            System.out.printf("  Downloading #%d: %s ... ", i + 1, filename);

            // Download to a .tmp file first; rename on success so a killed/timed-out
            // download never leaves a partial file that looks like a complete one.
            // Reddit: yt-dlp merges DASH streams and requires the output path to end in .mp4
            // otherwise it appends .mp4 itself, breaking the rename. Use .dl.mp4 for Reddit.
            Path tmp = "reddit".equals(v.getSource())
                    ? dir.resolve(filename + ".dl.mp4")
                    : dir.resolve(filename + ".tmp");
            tmp.toFile().deleteOnExit(); // clean up if JVM exits abnormally
            try {
                boolean ok;
                if ("bluesky".equals(v.getSource())) {
                    String bskyUrl = "https://bsky.app/profile/" + v.getAuthorHandle() + "/post/" + v.getPostId();
                    ok = downloadWithYtDlp(bskyUrl, tmp, null);
                } else if ("reddit".equals(v.getSource())) {
                    String redditUrl = v.getVideoUrl();
                    // v.redd.it needs Chrome cookies to merge DASH audio+video.
                    // External links (YouTube, Twitter, news) go through generic yt-dlp.
                    if (redditUrl != null && redditUrl.contains("v.redd.it")
                            || redditUrl != null && redditUrl.contains("reddit.com")) {
                        ok = downloadReddit(redditUrl, tmp);
                    } else {
                        ok = downloadWithYtDlp(redditUrl, tmp, null);
                    }
                } else if ("twitter".equals(v.getSource())) {
                    ok = downloadWithYtDlp(v.getVideoUrl(), tmp, null);
                } else if ("tiktok".equals(v.getSource())) {
                    ok = downloadWithYtDlp(v.getVideoUrl(), tmp, null);
                } else if ("dailymotion".equals(v.getSource())) {
                    // DailymotionApiService sets videoUrl = page URL; use yt-dlp to extract stream
                    ok = downloadWithYtDlp(v.getVideoUrl(), tmp, null);
                } else {
                    ok = downloadWithFfmpeg(v.getPlaylistUrl(), tmp);
                }

                if (ok) {
                    try {
                        java.nio.file.Files.move(tmp, dest,
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    } catch (IOException moveEx) {
                        java.nio.file.Files.move(tmp, dest,
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    v.setDownloadedFile(filename);
                    v.setDownloadedAt(Instant.now().toString());
                    // Download thumbnail locally so it doesn't expire (TikTok CDN URLs are signed)
                    if (v.getThumbnailUrl() != null && v.getThumbnailUrl().startsWith("http")) {
                        String thumbFile = v.getPostId() + "_thumb.jpg";
                        Path thumbPath = dir.resolve(thumbFile);
                        if (downloadThumbnail(v.getThumbnailUrl(), thumbPath)) {
                            v.setThumbnailUrl(thumbFile); // replace CDN URL with local filename
                        } else {
                            v.setThumbnailUrl(null); // clear expired URL
                        }
                    }
                    System.out.println("OK");
                } else {
                    tmp.toFile().delete();
                    System.out.println("FAILED");
                }
            } catch (Exception ex) {
                tmp.toFile().delete();
                System.out.println("ERROR: " + ex.getMessage());
            }
        }

        mergeMetadata(videos, existingByPostId, dir);
        System.out.println("  Metadata: " + dir.resolve("metadata.json"));
    }

    private Map<String, ObjectNode> loadExistingMetadata(Path dir) {
        Path metaPath = dir.resolve("metadata.json");
        if (!metaPath.toFile().exists()) return new HashMap<>();
        try {
            ArrayNode arr = (ArrayNode) objectMapper.readTree(metaPath.toFile());
            Map<String, ObjectNode> map = new HashMap<>();
            arr.forEach(n -> {
                String pid = n.path("postId").asText("");
                if (!pid.isEmpty()) map.put(pid, (ObjectNode) n);
            });
            return map;
        } catch (Exception e) {
            return new HashMap<>();
        }
    }

    /** Merge newly-downloaded videos into the existing pool. Old entries for other postIds are kept. */
    private void mergeMetadata(List<VideoPost> videos, Map<String, ObjectNode> existingByPostId, Path dir) throws IOException {
        // Start from the existing pool, then overwrite/add entries for newly-processed videos
        Map<String, ObjectNode> merged = new LinkedHashMap<>(existingByPostId);
        for (int i = 0; i < videos.size(); i++) {
            VideoPost v = videos.get(i);
            if (v.getDownloadedFile() == null || v.getDownloadedFile().isEmpty()) continue;
            merged.put(v.getPostId(), buildNode(v, i + 1));
        }
        ArrayNode root = objectMapper.createArrayNode();
        merged.values().forEach(root::add);
        objectMapper.writeValue(dir.resolve("metadata.json").toFile(), root);
    }

    private ObjectNode buildNode(VideoPost v, int rank) {
        ObjectNode entry = objectMapper.createObjectNode();
        entry.put("rank",   rank);
        entry.put("source", v.getSource());
        entry.put("postId", v.getPostId());

        if (v.getPostUri() != null) entry.put("postUri", v.getPostUri());
        if (v.getVideoUrl() != null) entry.put("videoUrl", v.getVideoUrl());

        ObjectNode author = entry.putObject("author");
        author.put("handle",      v.getAuthorHandle());
        author.put("displayName", v.getAuthorDisplayName());
        author.put("did",         v.getAuthorDid());

        entry.put("title",       v.getText());
        entry.put("description", v.getVideoAltText());
        entry.put("createdAt",   v.getCreatedAt());
        entry.set("hashtags",    objectMapper.valueToTree(v.getHashtags()));
        entry.set("langs",       objectMapper.valueToTree(v.getLangs()));

        if (v.getDuration() > 0) entry.put("durationSeconds", v.getDuration());

        ObjectNode engagement = entry.putObject("engagement");
        engagement.put("likes",    v.getLikes());
        engagement.put("reposts",  v.getReposts());
        engagement.put("replies",  v.getReplies());
        engagement.put("quotes",   v.getQuotes());
        engagement.put("score",    v.engagementScore());
        if (v.getViews() > 0) engagement.put("views", v.getViews());

        if (v.getThumbnailUrl() != null) entry.put("thumbnailUrl", v.getThumbnailUrl());
        if (v.getPlaylistUrl() != null)  entry.put("playlistUrl",  v.getPlaylistUrl());

        entry.put("downloadedFile", v.getDownloadedFile());
        entry.put("downloadedAt",   v.getDownloadedAt());
        if (v.getDiscoveredVia() != null) entry.put("discoveredVia", v.getDiscoveredVia());
        return entry;
    }

    /** Resolve a binary by checking common Homebrew locations first, then fall back to PATH. */
    private static String resolveBin(String name) {
        for (String prefix : new String[]{"/opt/homebrew/bin/", "/usr/local/bin/"}) {
            java.io.File f = new java.io.File(prefix + name);
            if (f.canExecute()) return f.getAbsolutePath();
        }
        return name;
    }

    private static final int DOWNLOAD_TIMEOUT_SECS = 120; // 2 min per video — kill if stuck

    private boolean downloadWithFfmpeg(String playlistUrl, Path dest) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    resolveBin("ffmpeg"), "-y",
                    "-timeout", "30000000",   // 30s socket timeout (microseconds)
                    "-i", playlistUrl, "-c", "copy",
                    dest.toAbsolutePath().toString()
            );
            pb.redirectErrorStream(true);
            process = pb.start();
            java.util.List<String> lines = new java.util.ArrayList<>();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                r.lines().forEach(lines::add);
            }
            if (!process.waitFor(DOWNLOAD_TIMEOUT_SECS, java.util.concurrent.TimeUnit.SECONDS)) {
                System.err.println("TIMEOUT after " + DOWNLOAD_TIMEOUT_SECS + "s");
                process.destroyForcibly();
                return false;
            }
            if (process.exitValue() != 0) {
                lines.stream().skip(Math.max(0, lines.size() - 5)).forEach(l -> System.err.println("  ffmpeg: " + l));
                return false;
            }
            return true;
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains("No such file")) {
                System.err.println("\nFFmpeg not found: brew install ffmpeg");
                System.exit(1);
            }
            System.err.println("\nError: " + e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) process.destroyForcibly();
            return false;
        }
    }

    /** Returns path to reddit cookies file if it exists, else null. */
    private static String redditCookiesFile() {
        java.io.File f = new java.io.File("./media/reddit_cookies.txt");
        return f.exists() ? f.getAbsolutePath() : null;
    }

    /**
     * Download a Reddit v.redd.it video. Reddit HLS+DASH streams require auth and
     * a separate audio track, so we cannot use the generic mp4 format selector.
     * Priority: manual cookies file → Chrome browser cookies.
     */
    private boolean downloadReddit(String videoUrl, Path dest) {
        Process process = null;
        try {
            java.util.List<String> cmd = new java.util.ArrayList<>(java.util.Arrays.asList(
                    resolveBin("yt-dlp"),
                    "--socket-timeout", "30",
                    "--retries", "3",
                    "--fragment-retries", "3",
                    "--merge-output-format", "mp4"
            ));
            String cookiesFile = redditCookiesFile();
            if (cookiesFile != null) {
                cmd.add("--cookies");
                cmd.add(cookiesFile);
            } else {
                cmd.add("--cookies-from-browser");
                cmd.add("chrome");
            }
            cmd.add("--output");
            cmd.add(dest.toAbsolutePath().toString());
            cmd.add(videoUrl);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            process = pb.start();
            java.util.List<String> lines = new java.util.ArrayList<>();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                r.lines().forEach(lines::add);
            }
            if (!process.waitFor(DOWNLOAD_TIMEOUT_SECS, java.util.concurrent.TimeUnit.SECONDS)) {
                System.err.println("TIMEOUT after " + DOWNLOAD_TIMEOUT_SECS + "s");
                process.destroyForcibly();
                return false;
            }
            if (process.exitValue() != 0) {
                lines.stream().skip(Math.max(0, lines.size() - 8)).forEach(l -> System.err.println("  yt-dlp: " + l));
                return false;
            }
            return true;
        } catch (IOException e) {
            System.err.println("\nError: " + e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) process.destroyForcibly();
            return false;
        }
    }

    private boolean downloadThumbnail(String url, Path dest) {
        try {
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(15_000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            conn.setRequestProperty("Referer", "https://www.tiktok.com/");
            if (conn.getResponseCode() != 200) return false;
            try (java.io.InputStream in = conn.getInputStream()) {
                Files.copy(in, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            return dest.toFile().length() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean downloadWithYtDlp(String videoUrl, Path dest, String cookiesFile) {
        Process process = null;
        try {
            java.util.List<String> cmd = new java.util.ArrayList<>(java.util.Arrays.asList(
                    resolveBin("yt-dlp"),
                    "--format", "best[ext=mp4]/best",
                    "--socket-timeout", "30",
                    "--retries", "3",
                    "--fragment-retries", "3"
            ));
            if (cookiesFile != null) {
                cmd.add("--cookies");
                cmd.add(cookiesFile);
            }
            cmd.add("--output");
            cmd.add(dest.toAbsolutePath().toString());
            cmd.add(videoUrl);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            process = pb.start();
            java.util.List<String> lines = new java.util.ArrayList<>();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                r.lines().forEach(lines::add);
            }
            if (!process.waitFor(DOWNLOAD_TIMEOUT_SECS, java.util.concurrent.TimeUnit.SECONDS)) {
                System.err.println("TIMEOUT after " + DOWNLOAD_TIMEOUT_SECS + "s");
                process.destroyForcibly();
                return false;
            }
            if (process.exitValue() != 0) {
                lines.stream().skip(Math.max(0, lines.size() - 8)).forEach(l -> System.err.println("  yt-dlp: " + l));
                return false;
            }
            return true;
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains("No such file")) {
                System.err.println("\nyt-dlp not found: brew install yt-dlp");
                System.exit(1);
            }
            System.err.println("\nError: " + e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) process.destroyForcibly();
            return false;
        }
    }
}
