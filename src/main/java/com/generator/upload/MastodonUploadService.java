package com.generator.upload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;

import java.net.Inet4Address;
import java.nio.file.Path;
import java.util.stream.Collectors;

public class MastodonUploadService {

    private static final String ACCESS_TOKEN = com.generator.config.Secrets.get("MASTODON_ACCESS_TOKEN");
    private static final String BASE_URL     = "https://mastodon.social";

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public MastodonUploadService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    private static final long MAX_UPLOAD_BYTES = 95L * 1024 * 1024; // Mastodon limit is 99 MB

    public String upload(Path videoPath, String title, String description, String hashtags) throws Exception {
        long fileSize = videoPath.toFile().length();
        if (fileSize > MAX_UPLOAD_BYTES)
            throw new RuntimeException("Video too large for Mastodon (" + fileSize / 1024 / 1024 + " MB > 95 MB limit) — skipping");
        System.out.println("Uploading to Mastodon...");

        RequestBody mediaBody = new MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", videoPath.getFileName().toString(),
                RequestBody.create(videoPath.toFile(), MediaType.get("video/mp4")))
            .addFormDataPart("description", title)
            .build();

        Request mediaReq = new Request.Builder()
            .url(BASE_URL + "/api/v2/media")
            .addHeader("Authorization", "Bearer " + ACCESS_TOKEN)
            .post(mediaBody)
            .build();

        // Force IPv4 and HTTP/1.1 — Mastodon connections fail with HTTP/2 stream resets
        OkHttpClient ipv4Client = client.newBuilder()
                .protocols(java.util.Collections.singletonList(okhttp3.Protocol.HTTP_1_1))
                .dns(host -> Dns.SYSTEM.lookup(host).stream()
                        .filter(a -> a instanceof Inet4Address)
                        .collect(Collectors.toList()))
                .writeTimeout(java.time.Duration.ofMinutes(5))
                .readTimeout(java.time.Duration.ofMinutes(5))
                .build();

        String mediaId;
        try (Response r = ipv4Client.newCall(mediaReq).execute()) {
            String raw = r.body().string();
            System.out.println("[Mastodon] Media upload response: " + raw.substring(0, Math.min(200, raw.length())));
            if (raw.trim().startsWith("<")) throw new RuntimeException("Mastodon returned HTML (rate limit or auth error): HTTP " + r.code());
            JsonNode json = mapper.readTree(raw);
            if (json.has("error")) throw new RuntimeException("Media upload failed: " + json.get("error"));
            mediaId = json.get("id").asText();
        }

        // Poll until Mastodon finishes processing the video (url becomes non-null)
        for (int i = 0; i < 24; i++) {
            Thread.sleep(5000);
            Request checkReq = new Request.Builder()
                .url(BASE_URL + "/api/v1/media/" + mediaId)
                .addHeader("Authorization", "Bearer " + ACCESS_TOKEN)
                .get().build();
            try (Response r = ipv4Client.newCall(checkReq).execute()) {
                String raw = r.body().string();
                if (raw.trim().startsWith("<")) throw new RuntimeException("Mastodon returned HTML during media polling (rate limit?): HTTP " + r.code());
                JsonNode j = mapper.readTree(raw);
                if (!j.path("url").isNull() && !j.path("url").asText("").isEmpty()) {
                    System.out.println("Mastodon media ready.");
                    break;
                }
                System.out.println("Mastodon media processing... (" + (i+1)*5 + "s)");
            }
        }

        String status = title + "\n\n" + description.substring(0, Math.min(description.length(), 400)) + "\n\n" + hashtags;

        RequestBody statusBody = new FormBody.Builder()
            .add("status", status)
            .add("media_ids[]", mediaId)
            .add("visibility", "public")
            .build();

        Request statusReq = new Request.Builder()
            .url(BASE_URL + "/api/v1/statuses")
            .addHeader("Authorization", "Bearer " + ACCESS_TOKEN)
            .post(statusBody)
            .build();

        try (Response r = ipv4Client.newCall(statusReq).execute()) {
            String raw = r.body().string();
            if (raw.trim().startsWith("<")) throw new RuntimeException("Mastodon returned HTML on status post: HTTP " + r.code());
            JsonNode json = mapper.readTree(raw);
            if (json.has("error")) throw new RuntimeException("Status post failed: " + json.get("error"));
            String url = json.get("url").asText();
            System.out.println("Uploaded to Mastodon! " + url);
            return url;
        }
    }
}
