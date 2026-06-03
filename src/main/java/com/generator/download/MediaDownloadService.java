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
import java.util.List;
import java.util.Map;

public class MediaDownloadService {

    private final ObjectMapper objectMapper = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    public void downloadVideos(List<VideoPost> videos, String platformFolder) throws IOException {
        Path dir = Paths.get(AppConfig.VIRAL_REELS_DIR, platformFolder);
        Files.createDirectories(dir);

        Map<String, ObjectNode> existingByPostId = loadExistingMetadata(dir);

        for (int i = 0; i < videos.size(); i++) {
            VideoPost v = videos.get(i);
            String filename = String.format("%02d_%s_%s.mp4", i + 1,
                    v.getAuthorHandle().replace(".", "_"), v.getPostId());
            Path dest = dir.resolve(filename);

            // Skip if already downloaded and file still exists on disk
            ObjectNode existing = existingByPostId.get(v.getPostId());
            if (existing != null && existing.has("downloadedFile")) {
                String existingFile = existing.path("downloadedFile").asText("");
                if (!existingFile.isEmpty() && dir.resolve(existingFile).toFile().exists()) {
                    System.out.printf("  Skipping #%d: %s (already have %s)%n", i + 1, v.getPostId(), existingFile);
                    v.setDownloadedFile(existingFile);
                    v.setDownloadedAt(existing.path("downloadedAt").asText(Instant.now().toString()));
                    continue;
                }
            }

            System.out.printf("  Downloading #%d: %s ... ", i + 1, filename);

            boolean ok = "dailymotion".equals(v.getSource())
                    ? downloadWithYtDlp(v.getVideoUrl(), dest)
                    : downloadWithFfmpeg(v.getPlaylistUrl(), dest);

            if (ok) {
                v.setDownloadedFile(filename);
                v.setDownloadedAt(Instant.now().toString());
                System.out.println("OK");
            } else {
                System.out.println("FAILED");
            }
        }

        writeMetadata(videos, dir);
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

    private void writeMetadata(List<VideoPost> videos, Path dir) throws IOException {
        ArrayNode root = objectMapper.createArrayNode();

        for (int i = 0; i < videos.size(); i++) {
            VideoPost v = videos.get(i);
            ObjectNode entry = objectMapper.createObjectNode();
            entry.put("rank",   i + 1);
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

            root.add(entry);
        }

        objectMapper.writeValue(dir.resolve("metadata.json").toFile(), root);
    }

    /** Resolve a binary by checking common Homebrew locations first, then fall back to PATH. */
    private static String resolveBin(String name) {
        for (String prefix : new String[]{"/opt/homebrew/bin/", "/usr/local/bin/"}) {
            java.io.File f = new java.io.File(prefix + name);
            if (f.canExecute()) return f.getAbsolutePath();
        }
        return name;
    }

    private boolean downloadWithFfmpeg(String playlistUrl, Path dest) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    resolveBin("ffmpeg"), "-y", "-i", playlistUrl, "-c", "copy",
                    dest.toAbsolutePath().toString()
            );
            pb.redirectErrorStream(true);
            Process process = pb.start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                r.lines().forEach(l -> {});
            }
            return process.waitFor() == 0;
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains("No such file")) {
                System.err.println("\nFFmpeg not found: brew install ffmpeg");
                System.exit(1);
            }
            System.err.println("\nError: " + e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean downloadWithYtDlp(String videoUrl, Path dest) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    resolveBin("yt-dlp"),
                    "--format", "best[ext=mp4]/best",
                    "--output", dest.toAbsolutePath().toString(),
                    videoUrl
            );
            pb.redirectErrorStream(true);
            Process process = pb.start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                r.lines().forEach(l -> {});
            }
            return process.waitFor() == 0;
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains("No such file")) {
                System.err.println("\nyt-dlp not found: brew install yt-dlp");
                System.exit(1);
            }
            System.err.println("\nError: " + e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
