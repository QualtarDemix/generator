package com.generator.upload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.*;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;

public class InstagramUploadService {

    private static final String IG_USER_ID   = "17841433638931727";
    private static final String ACCESS_TOKEN = com.generator.config.Secrets.get("ACCESS_TOKEN");
    private static final String GRAPH_URL    = "https://graph.facebook.com/v21.0";
    private static final String NGROK_API    = "http://127.0.0.1:4040/api/tunnels";
    private static final String NGROK_BIN    = "/opt/homebrew/bin/ngrok";
    private static final int    HTTP_PORT    = 8090;

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public InstagramUploadService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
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
        // Instagram Reels: H.264, AAC, max 60s, yuv420p, faststart
        ProcessBuilder pb = new ProcessBuilder(
            resolveBin("ffmpeg"), "-i", videoPath.toAbsolutePath().toString(),
            "-t", "60",
            "-c:v", "libx264", "-profile:v", "high", "-level", "4.0",
            "-pix_fmt", "yuv420p",
            "-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2",
            "-b:v", "3M", "-maxrate", "3M", "-bufsize", "6M",
            "-c:a", "aac", "-b:a", "128k", "-ac", "2",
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

        // Kill any process still holding the port from a previous crashed run
        try { new ProcessBuilder("fuser", "-k", HTTP_PORT + "/tcp").start().waitFor(); Thread.sleep(500); } catch (Exception ignored) {}

        String filename = reencoded.getName();
        HttpServer httpServer = HttpServer.create(new InetSocketAddress(HTTP_PORT), 0);
        httpServer.createContext("/" + filename, exchange -> {
            byte[] bytes = Files.readAllBytes(reencoded.toPath());
            exchange.getResponseHeaders().add("Content-Type", "video/mp4");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
        });
        httpServer.start();
        System.out.println("[Instagram] Local HTTP server started on port " + HTTP_PORT);

        Process ngrokProcess = null;
        if (!isNgrokRunning()) {
            System.out.println("[Instagram] Starting ngrok...");
            ngrokProcess = new ProcessBuilder(NGROK_BIN, "http", String.valueOf(HTTP_PORT))
                .redirectErrorStream(true)
                .start();
            for (int i = 0; i < 20; i++) {
                Thread.sleep(1500);
                if (isNgrokRunning()) break;
            }
        }

        try {
            String ngrokUrl = getNgrokUrl() + "/" + filename;
            System.out.println("[Instagram] Video URL: " + ngrokUrl);

            FormBody.Builder formBuilder = new FormBody.Builder()
                .add("video_url", ngrokUrl)
                .add("caption", caption)
                .add("access_token", ACCESS_TOKEN);
            if (isReel) {
                formBuilder.add("media_type", "REELS").add("share_to_feed", "true");
            } else {
                formBuilder.add("media_type", "VIDEO");
            }

            Request containerReq = new Request.Builder()
                .url(GRAPH_URL + "/" + IG_USER_ID + "/media")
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
                    .url(GRAPH_URL + "/" + containerId + "?fields=status_code,status&access_token=" + ACCESS_TOKEN)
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
                .url(GRAPH_URL + "/" + IG_USER_ID + "/media_publish")
                .post(new FormBody.Builder()
                    .add("creation_id", containerId)
                    .add("access_token", ACCESS_TOKEN)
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

            String postUrl = "https://www.instagram.com/p/" + mediaId;
            System.out.println("[Instagram] " + (isReel ? "Reel" : "Video post") + " uploaded! " + postUrl);
            return postUrl;

        } finally {
            httpServer.stop(0);
            if (ngrokProcess != null) ngrokProcess.destroy();
            reencoded.delete();
            System.out.println("[Instagram] Local HTTP server stopped.");
        }
    }

    private boolean isNgrokRunning() {
        try {
            Request req = new Request.Builder().url(NGROK_API).get().build();
            try (Response r = client.newCall(req).execute()) { return r.isSuccessful(); }
        } catch (Exception e) { return false; }
    }

    private String getNgrokUrl() throws Exception {
        Request req = new Request.Builder().url(NGROK_API).get().build();
        try (Response r = client.newCall(req).execute()) {
            JsonNode json = mapper.readTree(r.body().string());
            JsonNode tunnels = json.get("tunnels");
            if (tunnels == null || tunnels.isEmpty()) throw new RuntimeException("No ngrok tunnels found. Is ngrok running?");
            for (JsonNode tunnel : tunnels) {
                String url = tunnel.path("public_url").asText();
                if (url.startsWith("https://")) return url;
            }
            return tunnels.get(0).path("public_url").asText();
        }
    }
}
