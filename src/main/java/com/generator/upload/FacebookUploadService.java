package com.generator.upload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import okhttp3.*;

import java.io.File;
import java.nio.file.Path;

public class FacebookUploadService {

    private static final String GRAPH_API_URL = "https://graph.facebook.com/v19.0";

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public FacebookUploadService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    private String getPageToken() throws Exception {
        Request req = new Request.Builder()
            .url(GRAPH_API_URL + "/" + AppConfig.FACEBOOK_PAGE_ID + "?fields=access_token&access_token=" + AppConfig.FACEBOOK_USER_TOKEN)
            .get().build();
        try (Response r = client.newCall(req).execute()) {
            JsonNode json = mapper.readTree(r.body().string());
            if (json.has("error")) throw new RuntimeException("Token exchange failed: " + json.get("error"));
            return json.get("access_token").asText();
        }
    }

    public String upload(Path videoPath, String title, String description, String hashtags) throws Exception {
        System.out.println("Uploading to Facebook Page...");

        String pageToken = getPageToken();
        File videoFile = videoPath.toFile();

        String url = GRAPH_API_URL + "/" + AppConfig.FACEBOOK_PAGE_ID + "/videos";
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
                .url(url)
                .post(multipart)
                .build();

        try (Response response = client.newCall(request).execute()) {
            String raw = response.body().string();
            System.out.println("Facebook response: " + raw);
            JsonNode json = mapper.readTree(raw);

            if (json.has("error")) {
                throw new RuntimeException("Facebook API error: " + json.get("error").toString());
            }

            String videoId = json.get("id").asText();
            String videoUrl = "https://www.facebook.com/" + AppConfig.FACEBOOK_PAGE_ID + "/videos/" + videoId;
            System.out.println("Uploaded to Facebook! " + videoUrl);
            return videoUrl;
        }
    }
}
