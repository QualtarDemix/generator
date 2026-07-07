package com.generator.upload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import okhttp3.*;

import java.awt.Desktop;
import java.io.File;
import java.io.FileInputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;

public class TiktokUploadService {

    private static final String AUTH_URL   = "https://www.tiktok.com/v2/auth/authorize/";
    private static final String TOKEN_URL  = "https://open.tiktokapis.com/v2/oauth/token/";
    private static final String UPLOAD_URL = "https://open.tiktokapis.com/v2/post/publish/video/init/";

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public TiktokUploadService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    private String getAccessToken() throws Exception {
        File tokenFile = new File(AppConfig.TIKTOK_TOKEN);
        if (tokenFile.exists()) {
            JsonNode saved = mapper.readTree(tokenFile);
            System.out.println("Using saved TikTok token");
            return saved.get("access_token").asText();
        }

        String csrfState = Long.toHexString(System.currentTimeMillis());

        String authUrl = AUTH_URL
            + "?client_key=" + AppConfig.TIKTOK_CLIENT_KEY
            + "&scope=user.info.basic,video.publish,video.upload"
            + "&response_type=code"
            + "&redirect_uri=" + AppConfig.TIKTOK_REDIRECT_URI
            + "&state=" + csrfState;

        System.out.println("Opening TikTok login...");

        com.sun.net.httpserver.HttpServer server =
            com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(8890), 0);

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
            String msg = "TikTok authorization successful! You can close this window.";
            exchange.sendResponseHeaders(200, msg.length());
            exchange.getResponseBody().write(msg.getBytes());
            exchange.close();
            server.stop(0);
        });
        server.start();

        Desktop.getDesktop().browse(URI.create(authUrl));

        while (code[0] == null) Thread.sleep(500);

        RequestBody body = new FormBody.Builder()
            .add("client_key", AppConfig.TIKTOK_CLIENT_KEY)
            .add("client_secret", AppConfig.TIKTOK_CLIENT_SECRET)
            .add("code", code[0])
            .add("grant_type", "authorization_code")
            .add("redirect_uri", AppConfig.TIKTOK_REDIRECT_URI)
            .build();

        Request request = new Request.Builder()
            .url(TOKEN_URL)
            .post(body)
            .build();

        try (Response response = client.newCall(request).execute()) {
            String raw = response.body().string();
            System.out.println("TikTok token response: " + raw);
            JsonNode json = mapper.readTree(raw);
            tokenFile.getParentFile().mkdirs();
            mapper.writeValue(tokenFile, json);
            System.out.println("TikTok token saved");
            return json.get("access_token").asText();
        }
    }

    public String upload(Path videoPath, String title) throws Exception {
        System.out.println("Starting TikTok upload...");

        String accessToken = getAccessToken();

        File videoFile = videoPath.toFile();
        long fileSize = videoFile.length();

        String initPayload = """
        {
            "post_info": {
                "title": "%s",
                "privacy_level": "PUBLIC_TO_EVERYONE",
                "disable_duet": false,
                "disable_comment": false,
                "disable_stitch": false
            },
            "source_info": {
                "source": "FILE_UPLOAD",
                "video_size": %d,
                "chunk_size": %d,
                "total_chunk_count": 1
            }
        }
        """.formatted(title, fileSize, fileSize);

        Request initRequest = new Request.Builder()
            .url(UPLOAD_URL)
            .header("Authorization", "Bearer " + accessToken)
            .header("Content-Type", "application/json; charset=UTF-8")
            .post(RequestBody.create(initPayload, MediaType.get("application/json")))
            .build();

        String publishId;
        String uploadUrl;

        try (Response response = client.newCall(initRequest).execute()) {
            String raw = response.body().string();
            System.out.println("TikTok init response: " + raw);
            JsonNode json = mapper.readTree(raw);
            publishId = json.at("/data/publish_id").asText();
            uploadUrl = json.at("/data/upload_url").asText();
        }

        System.out.println("Uploading video chunk...");
        byte[] videoBytes = new FileInputStream(videoFile).readAllBytes();

        Request uploadRequest = new Request.Builder()
            .url(uploadUrl)
            .header("Content-Range", "bytes 0-" + (fileSize - 1) + "/" + fileSize)
            .header("Content-Length", String.valueOf(fileSize))
            .put(RequestBody.create(videoBytes, MediaType.get("video/mp4")))
            .build();

        try (Response response = client.newCall(uploadRequest).execute()) {
            System.out.println("TikTok upload response: " + response.code());
        }

        String url = "https://www.tiktok.com/@medianeutek/video/" + publishId;
        System.out.println("Uploaded to TikTok! Publish ID: " + publishId);
        return url;
    }
}
