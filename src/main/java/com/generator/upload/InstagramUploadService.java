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

    private String doUpload(Path videoPath, String title, String description, String hashtags, boolean isReel) throws Exception {
        String caption = title + "\n\n" + description.substring(0, Math.min(description.length(), 300)) + "\n\n" + hashtags;

        // Kill any process still holding the port from a previous crashed run
        try { new ProcessBuilder("fuser", "-k", HTTP_PORT + "/tcp").start().waitFor(); Thread.sleep(500); } catch (Exception ignored) {}

        String filename = videoPath.getFileName().toString();
        HttpServer httpServer = HttpServer.create(new InetSocketAddress(HTTP_PORT), 0);
        httpServer.createContext("/" + filename, exchange -> {
            byte[] bytes = Files.readAllBytes(videoPath);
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
