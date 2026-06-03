package com.generator.download;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.model.VideoPost;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.StreamSupport;

public class DailymotionApiService {

    private static final String API_BASE = "https://api.dailymotion.com";
    private static final String FIELDS = String.join(",",
        "id", "title", "description", "tags",
        "owner.username", "owner.screenname", "owner.id",
        "views_total", "likes_total", "comments_total",
        "created_time", "thumbnail_720_url", "url",
        "duration", "language", "channel"
    );

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public DailymotionApiService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    public List<VideoPost> getTop10TrendingVideos() throws Exception {
        return getTrendingVideos(40);
    }

    public List<VideoPost> getTrendingVideos(int limit) throws Exception {
        String url = API_BASE + "/videos?sort=trending&limit=" + Math.min(100, limit) + "&fields=" + FIELDS;

        System.out.println("Fetching Dailymotion trending videos...");

        Request request = new Request.Builder()
            .url(url)
            .header("User-Agent", "generator/1.0")
            .get().build();

        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                System.err.println("Dailymotion API error: " + response.code());
                return List.of();
            }

            JsonNode root = mapper.readTree(response.body().string());
            JsonNode list = root.get("list");
            if (list == null || !list.isArray()) return List.of();

            List<VideoPost> posts = new ArrayList<>();
            for (JsonNode item : list) {
                String postId      = item.path("id").asText("");
                String title       = item.path("title").asText("");
                String description = item.path("description").asText(null);
                String username    = item.path("owner.username").asText("unknown");
                String screenName  = item.path("owner.screenname").asText("");
                String ownerId     = item.path("owner.id").asText("");
                String videoUrl    = item.path("url").asText("");
                String thumbnail   = item.path("thumbnail_720_url").asText(null);
                String language    = item.path("language").asText(null);
                int likes          = item.path("likes_total").asInt(0);
                int comments       = item.path("comments_total").asInt(0);
                int views          = item.path("views_total").asInt(0);
                int duration       = item.path("duration").asInt(0);
                long createdEpoch  = item.path("created_time").asLong(0);
                String createdAt   = createdEpoch > 0 ? Instant.ofEpochSecond(createdEpoch).toString() : "";
                List<String> tags  = extractTags(item.get("tags"));
                List<String> langs = language != null ? List.of(language) : List.of();

                VideoPost post = new VideoPost(postId, null, username, screenName, ownerId,
                    title, description, tags, langs, createdAt, null, thumbnail,
                    likes, 0, comments, 0);
                post.setSource("dailymotion");
                post.setVideoUrl(videoUrl);
                post.setDuration(duration);
                post.setViews(views);
                posts.add(post);
            }

            System.out.println("Found " + posts.size() + " trending videos on Dailymotion.");
            return posts;
        }
    }

    private List<String> extractTags(JsonNode tagsNode) {
        if (tagsNode == null || !tagsNode.isArray()) return List.of();
        return StreamSupport.stream(tagsNode.spliterator(), false)
            .map(JsonNode::asText).toList();
    }
}
