package com.generator.upload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;

import java.io.File;
import java.nio.file.Path;

public class FacebookUploadService {

    private static final String GRAPH_API_URL = "https://graph.facebook.com/v19.0";

    private final OkHttpClient client;
    private final ObjectMapper mapper;
    private final String pageId;
    private final String userToken;

    public FacebookUploadService(OkHttpClient client, ObjectMapper mapper, String pageId, String userToken) {
        this.client    = client;
        this.mapper    = mapper;
        this.pageId    = pageId;
        this.userToken = userToken;
    }

    private String getPageToken() throws Exception {
        Request req = new Request.Builder()
            .url(GRAPH_API_URL + "/" + pageId + "?fields=access_token&access_token=" + userToken)
            .get().build();
        try (Response r = client.newCall(req).execute()) {
            JsonNode json = mapper.readTree(r.body().string());
            if (json.has("error")) throw new RuntimeException("Token exchange failed: " + json.get("error"));
            return json.get("access_token").asText();
        }
    }

    /** Backward-compat alias → regular video. */
    public String upload(Path videoPath, String title, String description, String hashtags) throws Exception {
        return uploadVideo(videoPath, title, description, hashtags);
    }

    public String uploadVideo(Path videoPath, String title, String description, String hashtags) throws Exception {
        System.out.println("[Facebook] Uploading as video...");

        String pageToken = getPageToken();
        File videoFile = videoPath.toFile();
        String caption = title + "\n\n" + description.substring(0, Math.min(description.length(), 400)) + "\n\n" + hashtags;

        RequestBody multipart = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("access_token", pageToken)
                .addFormDataPart("title", title)
                .addFormDataPart("description", caption)
                .addFormDataPart("content_category", "ENTERTAINMENT")
                .addFormDataPart("source", videoFile.getName(), RequestBody.create(videoFile, MediaType.get("video/mp4")))
                .build();

        Request request = new Request.Builder()
                .url(GRAPH_API_URL + "/" + pageId + "/videos")
                .post(multipart)
                .build();

        try (Response response = client.newCall(request).execute()) {
            String raw = response.body().string();
            System.out.println("[Facebook] Video response: " + raw.substring(0, Math.min(raw.length(), 300)));
            if (raw.isEmpty()) throw new RuntimeException("Empty response from Facebook API (HTTP " + response.code() + ")");
            JsonNode json = mapper.readTree(raw);
            if (json.has("error")) throw new RuntimeException("Facebook API error: " + json.get("error"));
            JsonNode idNode = json.get("id");
            if (idNode == null) throw new RuntimeException("No video ID in Facebook response: " + raw.substring(0, Math.min(raw.length(), 200)));
            String videoId = idNode.asText();
            String videoUrl = "https://www.facebook.com/" + pageId + "/videos/" + videoId;
            System.out.println("[Facebook] Video uploaded! " + videoUrl);
            return videoUrl;
        }
    }

    public String uploadReel(Path videoPath, String title, String description, String hashtags) throws Exception {
        System.out.println("[Facebook] Uploading as Reel...");

        String pageToken = getPageToken();
        File videoFile = videoPath.toFile();
        long fileSize = videoFile.length();
        String caption = title + "\n\n" + description.substring(0, Math.min(description.length(), 400)) + "\n\n" + hashtags;
        String reelsUrl = GRAPH_API_URL + "/" + pageId + "/video_reels";

        // Step 1: Initialize upload session
        Request initReq = new Request.Builder()
            .url(reelsUrl)
            .post(new FormBody.Builder()
                .add("upload_phase", "start")
                .add("file_size", String.valueOf(fileSize))
                .add("access_token", pageToken)
                .build())
            .build();

        String videoId, uploadUrl;
        try (Response r = client.newCall(initReq).execute()) {
            String raw = r.body().string();
            System.out.println("[Facebook] Reel init: " + raw);
            JsonNode json = mapper.readTree(raw);
            if (json.has("error")) throw new RuntimeException("Reel init failed: " + json.get("error"));
            videoId   = json.get("video_id").asText();
            uploadUrl = json.get("upload_url").asText();
        }

        // Step 2: Upload video bytes
        Request uploadReq = new Request.Builder()
            .url(uploadUrl)
            .addHeader("Authorization", "OAuth " + pageToken)
            .addHeader("file_size", String.valueOf(fileSize))
            .addHeader("offset", "0")
            .post(RequestBody.create(videoFile, MediaType.get("application/octet-stream")))
            .build();
        try (Response r = client.newCall(uploadReq).execute()) {
            String raw = r.body().string();
            System.out.println("[Facebook] Reel upload: " + raw);
            if (!r.isSuccessful()) throw new RuntimeException("Reel upload failed: " + raw);
        }

        // Step 3: Publish
        Request finishReq = new Request.Builder()
            .url(reelsUrl)
            .post(new FormBody.Builder()
                .add("upload_phase", "finish")
                .add("video_id", videoId)
                .add("video_state", "PUBLISHED")
                .add("title", title)
                .add("description", caption)
                .add("access_token", pageToken)
                .build())
            .build();
        try (Response r = client.newCall(finishReq).execute()) {
            String raw = r.body().string();
            System.out.println("[Facebook] Reel publish: " + raw);
            JsonNode json = mapper.readTree(raw);
            if (json.has("error")) throw new RuntimeException("Reel publish failed: " + json.get("error"));
        }

        String reelUrl = "https://www.facebook.com/" + pageId + "/videos/" + videoId;
        System.out.println("[Facebook] Reel uploaded! " + reelUrl);
        return reelUrl;
    }
}
