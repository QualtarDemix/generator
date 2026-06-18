package com.generator.upload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;

import java.awt.Desktop;
import java.io.File;
import java.net.URI;
import java.nio.file.Path;

public class DailymotionUploadService {

    private static final String AUTH_URL      = "https://api.dailymotion.com/oauth/token";
    private static final String UPLOAD_URL    = "https://api.dailymotion.com/file/upload";
    private static final String VIDEO_URL     = "https://api.dailymotion.com/me/videos";
    private static final String OAUTH_CONSENT = "https://api.dailymotion.com/oauth/authorize";

    private final OkHttpClient client;
    private final ObjectMapper mapper;
    private final String apiKey;
    private final String apiSecret;
    private final String tokenFilePath;

    public DailymotionUploadService(OkHttpClient client, ObjectMapper mapper, String apiKey, String apiSecret, String tokenFilePath) {
        this.client        = client;
        this.mapper        = mapper;
        this.apiKey        = apiKey;
        this.apiSecret     = apiSecret;
        this.tokenFilePath = tokenFilePath;
    }

    private String refreshToken(File tokenFile, String refreshToken) throws Exception {
        RequestBody body = new FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("client_id", apiKey)
                .add("client_secret", apiSecret)
                .add("refresh_token", refreshToken)
                .build();
        Request request = new Request.Builder().url(AUTH_URL).post(body).build();
        try (Response response = client.newCall(request).execute()) {
            String raw = response.body().string();
            JsonNode json = mapper.readTree(raw);
            if (json.has("error") || !json.has("access_token"))
                throw new RuntimeException("Token refresh failed: " + raw);
            mapper.writeValue(tokenFile, json);
            System.out.println("Dailymotion token refreshed.");
            return json.get("access_token").asText();
        }
    }

    private String getAccessToken() throws Exception {
        File tokenFile = new File(tokenFilePath);
        if (tokenFile.exists()) {
            JsonNode saved = mapper.readTree(tokenFile);
            String rt = saved.path("refresh_token").asText(null);
            if (rt != null && !rt.isEmpty()) {
                try {
                    return refreshToken(tokenFile, rt);
                } catch (Exception e) {
                    System.out.println("Dailymotion token refresh failed (" + e.getMessage() + "), trying saved token.");
                }
            }
            System.out.println("Using saved Dailymotion token");
            return saved.get("access_token").asText();
        }

        String authUrl = OAUTH_CONSENT
                + "?response_type=code"
                + "&client_id=" + apiKey
                + "&redirect_uri=http://localhost:8889"
                + "&scope=manage_videos";

        System.out.println("Opening browser for Dailymotion login...");

        com.sun.net.httpserver.HttpServer server =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(8889), 0);

        String[] code = {null};
        server.createContext("/", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            if (query != null) {
                for (String param : query.split("&")) {
                    if (param.startsWith("code=")) {
                        code[0] = param.substring(5);
                        break;
                    }
                }
            }
            String msg = "Success! You can close this window.";
            exchange.sendResponseHeaders(200, msg.length());
            exchange.getResponseBody().write(msg.getBytes());
            exchange.close();
            server.stop(0);
        });
        server.start();

        Desktop.getDesktop().browse(URI.create(authUrl));

        while (code[0] == null) Thread.sleep(500);

        RequestBody body = new FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("client_id", apiKey)
                .add("client_secret", apiSecret)
                .add("redirect_uri", "http://localhost:8889")
                .add("code", code[0])
                .build();

        Request request = new Request.Builder()
                .url(AUTH_URL)
                .post(body)
                .build();

        try (Response response = client.newCall(request).execute()) {
            String raw = response.body().string();
            System.out.println("Token response: " + raw);
            JsonNode json = mapper.readTree(raw);
            tokenFile.getParentFile().mkdirs();
            mapper.writeValue(tokenFile, json);
            System.out.println("Token saved to " + tokenFilePath);
            return json.get("access_token").asText();
        }
    }

    private String getUploadUrl(String accessToken) throws Exception {
        Request request = new Request.Builder()
            .url(UPLOAD_URL)
            .header("Authorization", "Bearer " + accessToken)
            .get()
            .build();

        try (Response response = client.newCall(request).execute()) {
            String raw = response.body().string();
            JsonNode json = mapper.readTree(raw);
            JsonNode urlNode = json.get("upload_url");
            if (urlNode == null)
                throw new RuntimeException("No upload_url in response (HTTP " + response.code() + "): " + raw);
            return urlNode.asText();
        }
    }

    private String uploadFile(String uploadUrl, Path videoPath) throws Exception {
        File videoFile = videoPath.toFile();

        RequestBody multipart = new MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", videoFile.getName(), RequestBody.create(videoFile, MediaType.get("video/mp4")))
            .build();

        Request request = new Request.Builder()
            .url(uploadUrl)
            .post(multipart)
            .build();

        System.out.println("[Dailymotion] Uploading file...");

        try (Response response = client.newCall(request).execute()) {
            String raw = response.body().string();
            JsonNode json = mapper.readTree(raw);
            JsonNode urlNode = json.get("url");
            if (urlNode == null)
                throw new RuntimeException("No url in file upload response: " + raw);
            return urlNode.asText();
        }
    }

    private String createVideo(String accessToken, String fileUrl, String title, String description, String hashtags) throws Exception {
        String tags = hashtags == null ? "" : hashtags.replaceAll("#", "").replaceAll("\\s+", ",");
        RequestBody body = new FormBody.Builder()
            .add("url", fileUrl)
            .add("title", title)
            .add("description", description + "\n\n" + (hashtags != null ? hashtags : ""))
            .add("tags", tags.isEmpty() ? "facts,viral" : tags)
            .add("channel", "fun")
            .add("published", "true")
            .add("private", "false")
            .add("is_created_for_kids", "false")
            .build();

        Request request = new Request.Builder()
            .url(VIDEO_URL + "?fields=id,url,title")
            .header("Authorization", "Bearer " + accessToken)
            .post(body)
            .build();

        try (Response response = client.newCall(request).execute()) {
            String rawResponse = response.body().string();
            System.out.println("[Dailymotion] Create video response: " + rawResponse);
            JsonNode json = mapper.readTree(rawResponse);
            JsonNode idNode = json.get("id");
            if (idNode == null)
                throw new RuntimeException("No id in create video response: " + rawResponse);
            String videoId = idNode.asText();
            String url = "https://www.dailymotion.com/video/" + videoId;
            System.out.println("Uploaded to Dailymotion! " + url);
            return url;
        }
    }

    public String upload(Path videoPath, String title, String description, String hashtags) throws Exception {
        System.out.println("[Dailymotion] Starting upload...");

        String accessToken = getAccessToken();
        System.out.println("[Dailymotion] Authenticated");

        String uploadUrl = getUploadUrl(accessToken);
        System.out.println("[Dailymotion] Got upload URL");

        String fileUrl = uploadFile(uploadUrl, videoPath);
        System.out.println("[Dailymotion] File uploaded, creating video entry...");

        return createVideo(accessToken, fileUrl, title, description, hashtags);
    }
}
