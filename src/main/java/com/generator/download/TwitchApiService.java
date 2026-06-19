package com.generator.download;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.model.VideoPost;
import okhttp3.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

public class TwitchApiService {

    private static final String TOKEN_URL    = "https://id.twitch.tv/oauth2/token";
    private static final String API_BASE     = "https://api.twitch.tv/helix";
    private static final String CLIENT_ID     = com.generator.config.Secrets.get("TWITCH_CLIENT_ID");
    private static final String CLIENT_SECRET = com.generator.config.Secrets.get("TWITCH_CLIENT_SECRET");

    private static final int TOP_GAMES      = 20;  // top games — catches BGMI, FreeFire, Valorant when trending
    private static final int CLIPS_PER_GAME = 15;  // clips per game per request

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public TwitchApiService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    /** Client-credentials OAuth — no user login needed, just app token. */
    private String getAppToken() throws Exception {
        RequestBody body = new FormBody.Builder()
            .add("client_id",     CLIENT_ID)
            .add("client_secret", CLIENT_SECRET)
            .add("grant_type",    "client_credentials")
            .build();
        Request req = new Request.Builder().url(TOKEN_URL).post(body).build();
        try (Response res = client.newCall(req).execute()) {
            JsonNode json = mapper.readTree(res.body().string());
            if (!json.has("access_token"))
                throw new RuntimeException("Twitch token error: " + json);
            return json.get("access_token").asText();
        }
    }

    /** Returns [{id, name}] for top games right now. */
    private List<JsonNode> getTopGames(String token) throws Exception {
        Request req = new Request.Builder()
            .url(API_BASE + "/games/top?first=" + TOP_GAMES)
            .header("Client-ID", CLIENT_ID)
            .header("Authorization", "Bearer " + token)
            .get().build();
        List<JsonNode> games = new ArrayList<>();
        try (Response res = client.newCall(req).execute()) {
            for (JsonNode g : mapper.readTree(res.body().string()).path("data"))
                games.add(g);
        }
        return games;
    }

    private List<VideoPost> fetchClips(String gameId, String gameName, String token) throws Exception {
        String startedAt = Instant.now().minus(7, ChronoUnit.DAYS).toString();
        String url = API_BASE + "/clips?game_id=" + gameId
                + "&first=" + CLIPS_PER_GAME
                + "&started_at=" + startedAt;
        Request req = new Request.Builder()
            .url(url)
            .header("Client-ID", CLIENT_ID)
            .header("Authorization", "Bearer " + token)
            .get().build();
        List<VideoPost> posts = new ArrayList<>();
        try (Response res = client.newCall(req).execute()) {
            if (!res.isSuccessful()) return posts;
            for (JsonNode clip : mapper.readTree(res.body().string()).path("data")) {
                String id      = clip.path("id").asText("");
                String clipUrl = clip.path("url").asText("");
                String title   = clip.path("title").asText(id);
                String channel = clip.path("broadcaster_name").asText("unknown");
                String broadId = clip.path("broadcaster_id").asText("");
                String thumb   = clip.path("thumbnail_url").isMissingNode() ? null : clip.path("thumbnail_url").asText(null);
                String created = clip.path("created_at").asText(Instant.now().toString());
                int    views   = clip.path("view_count").asInt(0);

                if (id.isEmpty() || clipUrl.isEmpty()) continue;

                String tag = gameName.replaceAll("[^a-zA-Z0-9]", "");
                VideoPost post = new VideoPost(
                    id, clipUrl,
                    channel.toLowerCase().replace(" ", "_"), channel,
                    broadId, title, gameName,
                    List.of(tag, "Twitch", "gaming", "clips"),
                    List.of("en"), created,
                    null, thumb,
                    views, 0, 0, 0  // use view_count as likes proxy
                );
                post.setSource("twitch");
                post.setVideoUrl(clipUrl);
                post.setViews(views);
                posts.add(post);
            }
        }
        return posts;
    }

    public List<VideoPost> getTrendingVideos(int limit) throws Exception {
        System.out.println("Fetching Twitch trending clips...");
        String token = getAppToken();
        List<JsonNode> games = getTopGames(token);
        List<VideoPost> all  = new ArrayList<>();

        for (JsonNode game : games) {
            if (all.size() >= limit) break;
            String gameId   = game.path("id").asText();
            String gameName = game.path("name").asText("Gaming");
            try {
                List<VideoPost> clips = fetchClips(gameId, gameName, token);
                all.addAll(clips);
                System.out.println("  " + gameName + ": " + clips.size() + " clip(s)");
                Thread.sleep(300);
            } catch (Exception e) {
                System.err.println("  " + gameName + ": error — " + e.getMessage());
            }
        }

        List<VideoPost> result = all.subList(0, Math.min(all.size(), limit));
        System.out.println("Found " + result.size() + " trending Twitch clips.");
        return result;
    }
}
