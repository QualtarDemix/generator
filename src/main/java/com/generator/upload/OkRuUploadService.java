package com.generator.upload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import okhttp3.*;

import java.awt.Desktop;
import java.io.File;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;
import java.util.TreeMap;

public class OkRuUploadService {

    private static final String AUTH_URL  = "https://connect.ok.ru/oauth/authorize";
    private static final String TOKEN_URL = "https://api.ok.ru/oauth/token.do";
    private static final String API_BASE  = "https://api.ok.ru/fb.do";
    private static final String REDIRECT  = "http://localhost:8890";

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public OkRuUploadService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    private static String md5(String input) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] bytes = md.digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /**
     * OK.ru REST API signature:
     * 1. session_secret = MD5(access_token + app_secret)
     * 2. Sort all params (excl. access_token and sig) alphabetically
     * 3. sig = MD5(key=value... + session_secret)
     */
    private String sign(Map<String, String> params, String accessToken) throws Exception {
        String sessionSecret = md5(accessToken + AppConfig.OKRU_APP_SECRET);
        StringBuilder sb = new StringBuilder();
        new TreeMap<>(params).forEach((k, v) -> sb.append(k).append("=").append(v));
        sb.append(sessionSecret);
        return md5(sb.toString());
    }

    private String getAccessToken() throws Exception {
        File tokenFile = new File(AppConfig.OKRU_TOKEN);
        if (tokenFile.exists()) {
            JsonNode saved = mapper.readTree(tokenFile);
            String token = saved.path("access_token").asText(null);
            if (token != null && !token.isEmpty()) {
                System.out.println("[OK.ru] Using saved access token");
                return token;
            }
        }

        // OAuth authorization_code flow
        String authUrl = AUTH_URL
                + "?client_id=" + AppConfig.OKRU_APP_ID
                + "&scope=VIDEO_CONTENT"
                + "&response_type=code"
                + "&redirect_uri=" + REDIRECT;

        System.out.println("[OK.ru] Opening browser for authorization...");
        com.sun.net.httpserver.HttpServer server =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(8890), 0);

        String[] code = {null};
        server.createContext("/", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            if (query != null) {
                for (String param : query.split("&")) {
                    if (param.startsWith("code=")) {
                        try { code[0] = java.net.URLDecoder.decode(param.substring(5), "UTF-8"); }
                        catch (Exception e) { code[0] = param.substring(5); }
                        break;
                    }
                }
            }
            String msg = "OK.ru authorized! You can close this window.";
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
                .add("client_id", AppConfig.OKRU_APP_ID)
                .add("client_secret", AppConfig.OKRU_APP_SECRET)
                .add("code", code[0])
                .add("redirect_uri", REDIRECT)
                .build();
        Request req = new Request.Builder().url(TOKEN_URL).post(body).build();
        try (Response resp = client.newCall(req).execute()) {
            String raw = resp.body().string();
            JsonNode json = mapper.readTree(raw);
            if (!json.has("access_token"))
                throw new RuntimeException("OK.ru token exchange failed: " + raw);
            tokenFile.getParentFile().mkdirs();
            mapper.writeValue(tokenFile, json);
            System.out.println("[OK.ru] Token saved to " + AppConfig.OKRU_TOKEN);
            return json.get("access_token").asText();
        }
    }

    /** Returns [upload_url, video_id]. */
    private String[] getUploadUrl(String accessToken) throws Exception {
        Map<String, String> params = new TreeMap<>();
        params.put("application_key", AppConfig.OKRU_APP_KEY);
        params.put("format", "json");
        params.put("method", "video.getUploadUrl");
        String sig = sign(params, accessToken);

        HttpUrl url = HttpUrl.parse(API_BASE).newBuilder()
                .addQueryParameter("application_key", AppConfig.OKRU_APP_KEY)
                .addQueryParameter("format", "json")
                .addQueryParameter("method", "video.getUploadUrl")
                .addQueryParameter("access_token", accessToken)
                .addQueryParameter("sig", sig)
                .build();

        Request req = new Request.Builder().url(url).get().build();
        try (Response resp = client.newCall(req).execute()) {
            String raw = resp.body().string();
            JsonNode json = mapper.readTree(raw);
            if (json.has("error_code"))
                throw new RuntimeException("video.getUploadUrl error: " + raw);
            return new String[]{
                json.path("upload_url").asText(),
                json.path("video_id").asText()
            };
        }
    }

    private void uploadFile(String uploadUrl, Path videoPath) throws Exception {
        File file = videoPath.toFile();
        RequestBody multipart = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("video_file", file.getName(),
                        RequestBody.create(file, MediaType.get("video/mp4")))
                .build();
        Request req = new Request.Builder().url(uploadUrl).post(multipart).build();
        System.out.println("[OK.ru] Uploading file...");
        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful())
                throw new RuntimeException("OK.ru file upload failed: HTTP " + resp.code() + " — " + resp.body().string());
        }
    }

    private void editVideo(String accessToken, String videoId, String title, String description) throws Exception {
        Map<String, String> params = new TreeMap<>();
        params.put("application_key", AppConfig.OKRU_APP_KEY);
        params.put("description", description != null ? description : "");
        params.put("format", "json");
        params.put("method", "video.edit");
        params.put("movie_id", videoId);
        params.put("title", title);
        String sig = sign(params, accessToken);

        FormBody.Builder form = new FormBody.Builder();
        params.forEach(form::add);
        form.add("access_token", accessToken);
        form.add("sig", sig);

        Request req = new Request.Builder().url(API_BASE).post(form.build()).build();
        try (Response resp = client.newCall(req).execute()) {
            String raw = resp.body().string();
            JsonNode json = mapper.readTree(raw);
            if (json.has("error_code"))
                throw new RuntimeException("video.edit error: " + raw);
        }
    }

    public String upload(Path videoPath, String title, String description, String hashtags) throws Exception {
        System.out.println("[OK.ru] Starting upload...");
        String accessToken = getAccessToken();
        System.out.println("[OK.ru] Authenticated");

        String[] uploadInfo = getUploadUrl(accessToken);
        String uploadUrl = uploadInfo[0];
        String videoId   = uploadInfo[1];
        System.out.println("[OK.ru] Got upload URL, video ID: " + videoId);

        uploadFile(uploadUrl, videoPath);
        System.out.println("[OK.ru] File uploaded, setting metadata...");

        String fullDesc = (description != null ? description : "")
                + (hashtags != null && !hashtags.isEmpty() ? "\n\n" + hashtags : "");
        editVideo(accessToken, videoId, title, fullDesc);

        String url = "https://ok.ru/video/" + videoId;
        System.out.println("[OK.ru] Uploaded! " + url);
        return url;
    }
}
