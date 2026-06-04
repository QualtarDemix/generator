package com.generator.upload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.*;

import java.io.File;
import java.nio.file.Path;
import java.time.Instant;

public class BlueskyUploadService {

    private static final String BASE_URL   = "https://bsky.social/xrpc";
    private static final String IDENTIFIER = com.generator.config.Secrets.get("BLUESKY_IDENTIFIER");
    private static final String PASSWORD   = com.generator.config.Secrets.get("BLUESKY_PASSWORD");

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public BlueskyUploadService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    private JsonNode createSession() throws Exception {
        ObjectNode body = mapper.createObjectNode();
        body.put("identifier", IDENTIFIER);
        body.put("password", PASSWORD);

        Request request = new Request.Builder()
            .url(BASE_URL + "/com.atproto.server.createSession")
            .post(RequestBody.create(mapper.writeValueAsBytes(body), MediaType.get("application/json")))
            .build();

        try (Response response = client.newCall(request).execute()) {
            String raw = response.body().string();
            System.out.println("Bluesky session: " + raw.substring(0, Math.min(200, raw.length())));
            JsonNode json = mapper.readTree(raw);
            if (json.has("error")) throw new RuntimeException("Auth failed: " + json.get("message").asText());
            return json;
        }
    }

    private static final long MAX_UPLOAD_BYTES = 90L * 1024 * 1024; // Bluesky hard limit ~100 MB

    private static String resolveBin(String name) {
        for (String prefix : new String[]{"/opt/homebrew/bin/", "/usr/local/bin/"}) {
            java.io.File f = new java.io.File(prefix + name);
            if (f.canExecute()) return f.getAbsolutePath();
        }
        return name;
    }

    private int[] getVideoDimensions(File videoFile) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(resolveBin("ffprobe"), "-v", "error",
                "-select_streams", "v:0",
                "-show_entries", "stream=width,height",
                "-of", "csv=p=0", videoFile.getAbsolutePath());
            pb.redirectErrorStream(true);
            p = pb.start();
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); return new int[]{1080, 1920}; }
            String out = new String(p.getInputStream().readAllBytes()).trim();
            String[] parts = out.split(",");
            if (parts.length == 2) return new int[]{Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())};
        } catch (Exception ignored) { if (p != null) p.destroyForcibly(); }
        return new int[]{1080, 1920}; // default portrait fallback
    }

    private File reencodeVideo(Path videoPath) throws Exception {
        File out = File.createTempFile("bluesky-", ".mp4");
        out.deleteOnExit();
        // 2 Mbit/s + max 175s → at most ~43 MB; main profile for Bluesky processor compatibility
        ProcessBuilder pb = new ProcessBuilder(
            resolveBin("ffmpeg"), "-i", videoPath.toAbsolutePath().toString(),
            "-t", "175",
            "-c:v", "libx264", "-profile:v", "main", "-level", "4.0",
            "-pix_fmt", "yuv420p",
            "-vf", "scale='min(1920,iw)':trunc(ow/2*2*dar/2)*2",
            "-b:v", "2M", "-maxrate", "2.5M", "-bufsize", "4M",
            "-c:a", "aac", "-b:a", "128k", "-ac", "2",
            "-movflags", "+faststart",
            out.getAbsolutePath(), "-y"
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String ffmpegOutput = new String(p.getInputStream().readAllBytes());
        int code = p.waitFor();
        if (code != 0) throw new RuntimeException("ffmpeg re-encode failed (exit " + code + "): " + ffmpegOutput.substring(Math.max(0, ffmpegOutput.length()-300)));
        long kb = out.length() / 1024;
        System.out.println("[Bluesky] Re-encoded: " + out.getName() + " (" + kb + " KB)");
        if (out.length() > MAX_UPLOAD_BYTES) {
            out.delete();
            throw new RuntimeException("Video too large after re-encode (" + kb + " KB > 90 MB limit) — skipping");
        }
        return out;
    }

    private String getServiceToken(String pdsUrl, String accessToken) throws Exception {
        // Token audience must be the user's PDS DID
        String pdsDid = "did:web:" + pdsUrl.replace("https://", "").replaceAll("/+$", "");
        Request request = new Request.Builder()
            .url(pdsUrl + "/xrpc/com.atproto.server.getServiceAuth?aud=" + pdsDid + "&lxm=com.atproto.repo.uploadBlob")
            .header("Authorization", "Bearer " + accessToken)
            .get()
            .build();
        try (Response response = client.newCall(request).execute()) {
            String raw = response.body().string();
            JsonNode json = mapper.readTree(raw);
            JsonNode tokenNode = json.get("token");
            if (tokenNode == null) throw new RuntimeException("No token in service auth response: " + raw);
            return tokenNode.asText();
        }
    }

    private JsonNode uploadVideo(String serviceToken, String accessToken, String did, File videoFile) throws Exception {
        OkHttpClient uploadClient = client.newBuilder()
            .readTimeout(java.time.Duration.ofMinutes(5))
            .writeTimeout(java.time.Duration.ofMinutes(5))
            .build();

        Request uploadRequest = new Request.Builder()
            .url("https://video.bsky.app/xrpc/app.bsky.video.uploadVideo?did=" + did + "&name=short.mp4")
            .header("Authorization", "Bearer " + serviceToken)
            .header("Content-Type", "video/mp4")
            .post(RequestBody.create(videoFile, MediaType.get("video/mp4")))
            .build();

        String jobId;
        try (Response response = uploadClient.newCall(uploadRequest).execute()) {
            String raw = response.body().string();
            System.out.println("[Bluesky] Video upload response: " + raw.substring(0, Math.min(200, raw.length())));
            if (raw.startsWith("<"))
                throw new RuntimeException("Video upload failed (HTTP " + response.code() + ") — HTML response (server error or rate limit)");
            JsonNode json = mapper.readTree(raw);
            if (json.has("error")) throw new RuntimeException("Video upload failed (HTTP " + response.code() + "): " + json.path("error").asText() + " — " + json.path("message").asText(""));
            jobId = json.get("jobId").asText();
        }

        System.out.println("[Bluesky] Processing jobId: " + jobId);
        for (int i = 0; i < 40; i++) {
            Thread.sleep(4000);
            Request statusRequest = new Request.Builder()
                .url("https://video.bsky.app/xrpc/app.bsky.video.getJobStatus?jobId=" + jobId)
                .header("Authorization", "Bearer " + accessToken)
                .get()
                .build();
            try (Response response = client.newCall(statusRequest).execute()) {
                String raw = response.body().string();
                JsonNode status = mapper.readTree(raw);
                String state = status.path("jobStatus").path("state").asText();
                System.out.println("[Bluesky] State: " + state);
                if ("JOB_STATE_COMPLETED".equals(state)) return status.path("jobStatus").path("blob");
                if ("JOB_STATE_FAILED".equals(state)) {
                    String err = status.path("jobStatus").path("error").asText("unknown");
                    String msg = status.path("jobStatus").path("message").asText("");
                    throw new RuntimeException("Video processing failed: " + err + (msg.isEmpty() ? "" : " — " + msg));
                }
            }
        }
        throw new RuntimeException("Video processing timed out");
    }

    private String createPost(String accessToken, String pdsUrl, String did, JsonNode blob, int width, int height, String title, String description, String hashtags) throws Exception {
        ObjectNode embed = mapper.createObjectNode();
        embed.put("$type", "app.bsky.embed.video");
        embed.set("video", blob);
        ObjectNode aspectRatio = mapper.createObjectNode();
        aspectRatio.put("width", width);
        aspectRatio.put("height", height);
        embed.set("aspectRatio", aspectRatio);

        String tagLine = (hashtags != null && !hashtags.isBlank()) ? hashtags : "#fyp";
        String text = title + "\n\n" + description + "\n\n" + tagLine;
        if (text.length() > 300) text = text.substring(0, 297) + "...";

        ObjectNode record = mapper.createObjectNode();
        record.put("$type", "app.bsky.feed.post");
        record.put("text", text);
        record.put("createdAt", Instant.now().toString());
        record.set("embed", embed);

        ObjectNode body = mapper.createObjectNode();
        body.put("repo", did);
        body.put("collection", "app.bsky.feed.post");
        body.set("record", record);

        Request request = new Request.Builder()
            .url(pdsUrl + "/xrpc/com.atproto.repo.createRecord")
            .header("Authorization", "Bearer " + accessToken)
            .post(RequestBody.create(mapper.writeValueAsBytes(body), MediaType.get("application/json")))
            .build();

        try (Response response = client.newCall(request).execute()) {
            String raw = response.body().string();
            System.out.println("Bluesky post: " + raw);
            JsonNode json = mapper.readTree(raw);
            if (json.has("error")) throw new RuntimeException("Post failed: " + json.get("message").asText());
            String uri = json.get("uri").asText();
            String rkey = uri.substring(uri.lastIndexOf('/') + 1);
            return "https://bsky.app/profile/" + did + "/post/" + rkey;
        }
    }

    public String upload(Path videoPath, String title, String description, String hashtags) throws Exception {
        System.out.println("Uploading to Bluesky...");

        JsonNode session = createSession();
        String accessToken = session.get("accessJwt").asText();
        String did = session.get("did").asText();
        String pdsUrl = session.get("didDoc").get("service").get(0).get("serviceEndpoint").asText();
        System.out.println("[Bluesky] Authenticated as: " + session.get("handle").asText() + " PDS: " + pdsUrl);

        File reencoded = reencodeVideo(videoPath);
        int[] dims = getVideoDimensions(reencoded);
        // Get service token AFTER re-encoding — it's short-lived and would expire during long encodes
        String serviceToken = getServiceToken(pdsUrl, accessToken);
        JsonNode blob = uploadVideo(serviceToken, accessToken, did, reencoded);
        System.out.println("[Bluesky] Video processed and ready");

        String postUrl = createPost(accessToken, pdsUrl, did, blob, dims[0], dims[1], title, description, hashtags);
        System.out.println("Uploaded to Bluesky! " + postUrl);
        return postUrl;
    }
}
