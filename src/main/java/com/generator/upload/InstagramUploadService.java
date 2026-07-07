package com.generator.upload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.*;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;

public class InstagramUploadService {

    private static final String GRAPH_URL       = "https://graph.facebook.com/v21.0";
    private static final String CLOUDFLARED_BIN = "/opt/homebrew/bin/cloudflared";
    private static final int    HTTP_PORT       = 8090;

    private final OkHttpClient client;
    private final ObjectMapper mapper;
    private final String userId;
    private final String accessToken;

    public InstagramUploadService(OkHttpClient client, ObjectMapper mapper, String userId, String accessToken) {
        this.client      = client;
        this.mapper      = mapper;
        this.userId      = userId;
        this.accessToken = accessToken;
    }

    /** Backward-compat alias → reel. */
    public String upload(Path videoPath, String title, String description, String hashtags) throws Exception {
        return uploadReel(videoPath, title, description, hashtags);
    }

    public String uploadReel(Path videoPath, String title, String description, String hashtags) throws Exception {
        System.out.println("[Instagram] Uploading as Reel...");
        return doUpload(videoPath, title, description, hashtags, true);
    }

    public String uploadVideo(Path videoPath, String title, String description, String hashtags) throws Exception {
        System.out.println("[Instagram] Uploading as video post...");
        return doUpload(videoPath, title, description, hashtags, false);
    }

    private static String resolveBin(String name) {
        for (String prefix : new String[]{"/opt/homebrew/bin/", "/usr/local/bin/"}) {
            java.io.File f = new java.io.File(prefix + name);
            if (f.canExecute()) return f.getAbsolutePath();
        }
        return name;
    }

    private java.io.File reencodeForInstagram(Path videoPath) throws Exception {
        java.io.File out = java.io.File.createTempFile("ig-reel-", ".mp4");
        out.deleteOnExit();
        // Instagram Reels: H.264 high, AAC, 9:16 aspect ratio (1080x1920), yuv420p, faststart.
        // Landscape/square videos are scaled down and padded with black bars to 9:16.
        ProcessBuilder pb = new ProcessBuilder(
            resolveBin("ffmpeg"), "-i", videoPath.toAbsolutePath().toString(),
            "-t", "60",
            "-c:v", "libx264", "-profile:v", "high", "-level", "4.0",
            "-pix_fmt", "yuv420p",
            "-vf", "scale=1080:1920:force_original_aspect_ratio=decrease,pad=1080:1920:(ow-iw)/2:(oh-ih)/2:black,setsar=1",
            "-r", "30",
            "-b:v", "3M", "-maxrate", "4M", "-bufsize", "6M",
            "-c:a", "aac", "-b:a", "128k", "-ar", "44100", "-ac", "2",
            "-movflags", "+faststart",
            out.getAbsolutePath(), "-y"
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String ffOut = new String(p.getInputStream().readAllBytes());
        int code = p.waitFor();
        if (code != 0) throw new RuntimeException("ffmpeg re-encode failed (exit " + code + "): " + ffOut.substring(Math.max(0, ffOut.length()-300)));
        System.out.println("[Instagram] Re-encoded: " + out.getName() + " (" + out.length()/1024 + " KB)");
        return out;
    }

    private String doUpload(Path videoPath, String title, String description, String hashtags, boolean isReel) throws Exception {
        String safeDesc = description != null ? description : title;
        String caption = title + "\n\n" + safeDesc.substring(0, Math.min(safeDesc.length(), 300)) + "\n\n" + hashtags;

        java.io.File reencoded = reencodeForInstagram(videoPath);

        // Kill any existing tunnel so we can bind to HTTP_PORT cleanly
        killExistingTunnel();

        HttpServer httpServer = HttpServer.create(new InetSocketAddress(HTTP_PORT), 0);
        final java.io.File servedFile = reencoded;
        httpServer.createContext("/" + reencoded.getName(), exchange -> {
            byte[] bytes = Files.readAllBytes(servedFile.toPath());
            exchange.getResponseHeaders().set("Content-Type", "video/mp4");
            exchange.sendResponseHeaders(200, bytes.length);
            try (java.io.OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
        });
        httpServer.start();
        System.out.println("[Instagram] HTTP server started on port " + HTTP_PORT);

        Process tunnelProcess = new ProcessBuilder(CLOUDFLARED_BIN, "tunnel", "--url",
                "http://localhost:" + HTTP_PORT)
            .redirectErrorStream(true).start();
        Thread.sleep(3000); // wait for tunnel to establish

        try {
            String tunnelUrl = getCloudflaredUrl(tunnelProcess);
            String videoUrl = tunnelUrl + "/" + reencoded.getName();
            System.out.println("[Instagram] Video URL: " + videoUrl);

            FormBody.Builder formBuilder = new FormBody.Builder()
                .add("video_url", videoUrl)
                .add("caption", caption)
                .add("access_token", accessToken);
            if (isReel) {
                formBuilder.add("media_type", "REELS").add("share_to_feed", "true");
            } else {
                formBuilder.add("media_type", "VIDEO");
            }

            Request containerReq = new Request.Builder()
                .url(GRAPH_URL + "/" + userId + "/media")
                .post(formBuilder.build())
                .build();

            String containerId;
            try (Response r = client.newCall(containerReq).execute()) {
                String raw = r.body().string();
                System.out.println("[Instagram] Container: " + raw);
                JsonNode json = mapper.readTree(raw);
                if (json.has("error")) throw new RuntimeException("Container failed: " + json.get("error"));
                containerId = json.get("id").asText();
            }

            System.out.println("[Instagram] Waiting for processing...");
            for (int i = 0; i < 24; i++) {
                Thread.sleep(5000);
                Request statusReq = new Request.Builder()
                    .url(GRAPH_URL + "/" + containerId + "?fields=status_code,status&access_token=" + accessToken)
                    .get().build();
                try (Response r = client.newCall(statusReq).execute()) {
                    JsonNode json = mapper.readTree(r.body().string());
                    String status = json.path("status_code").asText();
                    System.out.println("[Instagram] Status: " + status);
                    if ("FINISHED".equals(status)) break;
                    if ("ERROR".equals(status)) throw new RuntimeException("Processing error: " + json.path("status").asText());
                }
            }

            Request publishReq = new Request.Builder()
                .url(GRAPH_URL + "/" + userId + "/media_publish")
                .post(new FormBody.Builder()
                    .add("creation_id", containerId)
                    .add("access_token", accessToken)
                    .build())
                .build();

            String mediaId;
            try (Response r = client.newCall(publishReq).execute()) {
                String raw = r.body().string();
                System.out.println("[Instagram] Publish: " + raw);
                JsonNode json = mapper.readTree(raw);
                if (json.has("error")) throw new RuntimeException("Publish failed: " + json.get("error"));
                mediaId = json.get("id").asText();
            }

            // Fetch the real permalink (numeric media ID is not a valid web URL)
            String postUrl = "https://www.instagram.com/p/" + mediaId;
            try {
                Request permalinkReq = new Request.Builder()
                    .url(GRAPH_URL + "/" + mediaId + "?fields=permalink&access_token=" + accessToken)
                    .get().build();
                try (Response r = client.newCall(permalinkReq).execute()) {
                    JsonNode json = mapper.readTree(r.body().string());
                    String permalink = json.path("permalink").asText("");
                    if (!permalink.isEmpty()) postUrl = permalink;
                }
            } catch (Exception ignored) {}

            System.out.println("[Instagram] " + (isReel ? "Reel" : "Video post") + " uploaded! " + postUrl);
            return postUrl;

        } finally {
            httpServer.stop(0);
            tunnelProcess.destroy();
            reencoded.delete();
            System.out.println("[Instagram] Server and tunnel stopped.");
        }
    }

    private void killExistingTunnel() {
        try {
            new ProcessBuilder("pkill", "-f", "cloudflared").start().waitFor();
        } catch (Exception ignored) {}
        // Also free port 8090 in case a previous HttpServer didn't shut down cleanly
        try {
            Process lsof = new ProcessBuilder("lsof", "-ti", ":" + HTTP_PORT).start();
            String pids = new String(lsof.getInputStream().readAllBytes()).trim();
            lsof.waitFor();
            if (!pids.isEmpty()) {
                for (String pid : pids.split("\\s+")) {
                    if (!pid.isBlank()) new ProcessBuilder("kill", "-9", pid).start().waitFor();
                }
                System.out.println("[Instagram] Freed port " + HTTP_PORT + " (pid " + pids.replace('\n',' ') + ")");
            }
        } catch (Exception ignored) {}
        try { Thread.sleep(800); } catch (Exception ignored) {}
    }

    /**
     * Reads cloudflared stdout to find the assigned trycloudflare.com URL.
     * cloudflared prints: "Your quick Tunnel has been created! Visit it at: https://xxx.trycloudflare.com"
     */
    private String getCloudflaredUrl(Process tunnelProcess) throws Exception {
        java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(tunnelProcess.getInputStream()));
        java.util.concurrent.ExecutorService exec = java.util.concurrent.Executors.newSingleThreadExecutor();
        java.util.concurrent.Future<String> future = exec.submit(() -> {
            String line;
            while ((line = reader.readLine()) != null) {
                // cloudflared logs the URL to stderr as JSON — look for trycloudflare.com
                if (line.contains("trycloudflare.com")) {
                    int start = line.indexOf("https://");
                    if (start >= 0) {
                        String url = line.substring(start).split("\\s")[0].replaceAll("[\"\\\\]", "");
                        if (url.startsWith("https://")) return url;
                    }
                }
            }
            return null;
        });
        try {
            String url = future.get(15, java.util.concurrent.TimeUnit.SECONDS);
            if (url != null) return url;
        } catch (Exception ignored) {}
        exec.shutdownNow();
        throw new RuntimeException("Cloudflare tunnel URL not found after 15s");
    }
}
