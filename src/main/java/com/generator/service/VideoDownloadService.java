package com.generator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Random;

public class VideoDownloadService {

    private final OkHttpClient client;
    private final ObjectMapper mapper;
    private final Random random = new Random();

    public VideoDownloadService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    public boolean download(String query, Path outputPath) throws Exception {
        if (AppConfig.PEXELS_API_KEY == null || AppConfig.PEXELS_API_KEY.isBlank()) {
            System.out.println("No Pexels key — using plain background");
            return false;
        }

        System.out.println("Fetching background video for: '" + query + "'");

        Request searchRequest = new Request.Builder()
            .url(AppConfig.PEXELS_API_URL + "?query=" + query + "&per_page=10&orientation=portrait")
            .header("Authorization", AppConfig.PEXELS_API_KEY)
            .build();

        try (Response searchResponse = client.newCall(searchRequest).execute()) {
            String body = searchResponse.body().string();
            JsonNode root = mapper.readTree(body);
            JsonNode videos = root.get("videos");

            if (videos == null || videos.isEmpty()) {
                System.out.println("No videos found — using plain background");
                return false;
            }

            int pick = random.nextInt(Math.min(5, videos.size()));
            JsonNode video = videos.get(pick);
            JsonNode files = video.get("video_files");

            String bestUrl = null;
            int bestHeight = 0;
            for (JsonNode file : files) {
                int height = file.get("height").asInt();
                if (height > bestHeight) {
                    bestHeight = height;
                    bestUrl = file.get("link").asText();
                }
            }

            if (bestUrl == null) {
                System.out.println("No valid video file found");
                return false;
            }

            Request downloadRequest = new Request.Builder()
                .url(bestUrl)
                .header("User-Agent", "Mozilla/5.0")
                .build();

            try (Response downloadResponse = client.newCall(downloadRequest).execute();
                 InputStream inputStream = downloadResponse.body().byteStream();
                 FileOutputStream outputStream = new FileOutputStream(outputPath.toFile())) {

                byte[] buffer = new byte[8192];
                int bytesRead;
                while ((bytesRead = inputStream.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, bytesRead);
                }
            }

            System.out.println("Background video downloaded");
            return true;
        }
    }
}
