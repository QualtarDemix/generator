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
                continue;
            }

            System.out.printf("  Downloading #%d: %s ... ", i + 1, filename);

            // Download to a .tmp file first; rename on success so a killed/timed-out
            // download never leaves a partial file that looks like a complete one.
            Path tmp = dir.resolve(filename + ".tmp");
            tmp.toFile().deleteOnExit(); // clean up if JVM exits abnormally
            // dailymotion and reddit both need yt-dlp (separate audio/video streams)
            boolean ok = ("dailymotion".equals(v.getSource()) || "reddit".equals(v.getSource()))
                    ? downloadWithYtDlp(v.getVideoUrl(), tmp)
                    : downloadWithFfmpeg(v.getPlaylistUrl(), tmp);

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
                System.out.println("OK");
            } else {
                tmp.toFile().delete(); // remove partial .tmp on failure
                System.out.println("FAILED");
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
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                r.lines().forEach(l -> {});
            }
            if (!process.waitFor(DOWNLOAD_TIMEOUT_SECS, java.util.concurrent.TimeUnit.SECONDS)) {
                System.err.println("TIMEOUT after " + DOWNLOAD_TIMEOUT_SECS + "s");
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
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

    private boolean downloadWithYtDlp(String videoUrl, Path dest) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    resolveBin("yt-dlp"),
                    "--format", "best[ext=mp4]/best",
                    "--socket-timeout", "30",
                    "--retries", "3",
                    "--fragment-retries", "3",
                    "--output", dest.toAbsolutePath().toString(),
                    videoUrl
            );
            pb.redirectErrorStream(true);
            process = pb.start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                r.lines().forEach(l -> {});
            }
            if (!process.waitFor(DOWNLOAD_TIMEOUT_SECS, java.util.concurrent.TimeUnit.SECONDS)) {
                System.err.println("TIMEOUT after " + DOWNLOAD_TIMEOUT_SECS + "s");
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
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
