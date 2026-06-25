package com.generator.download;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.model.VideoPost;
import okhttp3.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Discovers trending video tweets using Twitter's web-client guest-token API.
 * No developer account required — uses the same bearer token as twitter.com itself.
 *
 * Targets Indian male 18-30 audience: Haryanvi/Bhojpuri dance, Bollywood tease, item songs.
 * All in on the one genre that drives fastest subscriptions for this demographic.
 *
 * Gracefully degrades: if Twitter blocks the guest token, returns empty list so
 * the pipeline continues with other sources unaffected.
 */
public class TwitterApiService {

    // Twitter web-client bearer token — public, embedded in twitter.com JS bundle
    private static final String BEARER =
        com.generator.config.Secrets.get("TWITTER_BEARER");

    // What Indian males actually watch and share: politics, shock/viral, sleaze, local.
    // Google Trends won't surface most of this — these hashtags are the real signal.
    private static final List<String> QUERIES = List.of(
        // Politics — massive engagement driver, daily spikes
        "#IndianPolitics filter:native_video",
        "#BJP filter:native_video",
        "#Modi filter:native_video",
        "#Congress filter:native_video",
        "#IndiaNews filter:native_video",
        // Shock & viral — fights, police, "you won't believe" content
        "#ViralIndia filter:native_video",
        "#IndiaViral filter:native_video",
        "#Desi filter:native_video",
        "#IndianViral filter:native_video",
        // Sleaze / provocative — Haryanvi/Bhojpuri/Bollywood dance
        "#HaryanviSong filter:native_video",
        "#BhojpuriSong filter:native_video",
        "#SapnaChoudhary filter:native_video",
        "#ItemSong filter:native_video",
        "#DesiGirl filter:native_video",
        "#BollywoodHot filter:native_video",
        // Local/regional
        "#UPNews filter:native_video",
        "#BiharNews filter:native_video"
    );

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public TwitterApiService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    /** Obtain a short-lived guest token — no user login required. */
    private String getGuestToken() throws Exception {
        Request req = new Request.Builder()
            .url("https://api.twitter.com/1.1/guest/activate.json")
            .post(RequestBody.create(new byte[0]))
            .header("Authorization", "Bearer " + BEARER)
            .build();
        try (Response res = client.newCall(req).execute()) {
            if (!res.isSuccessful())
                throw new RuntimeException("HTTP " + res.code());
            JsonNode json = mapper.readTree(res.body().string());
            String token = json.path("guest_token").asText("");
            if (token.isEmpty()) throw new RuntimeException("empty guest_token");
            return token;
        }
    }

    private List<VideoPost> searchQuery(String query, String guestToken) throws Exception {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
        String url = "https://api.twitter.com/1.1/search/tweets.json"
            + "?q=" + encoded
            + "&count=50&result_type=mixed&tweet_mode=extended";

        Request req = new Request.Builder()
            .url(url)
            .header("Authorization", "Bearer " + BEARER)
            .header("x-guest-token", guestToken)
            .get().build();

        List<VideoPost> posts = new ArrayList<>();
        try (Response res = client.newCall(req).execute()) {
            if (!res.isSuccessful()) return posts;
            JsonNode root = mapper.readTree(res.body().string());
            for (JsonNode tweet : root.path("statuses")) {
                // Must contain a native video or animated gif
                JsonNode media = tweet.path("extended_entities").path("media");
                if (!media.isArray() || media.isEmpty()) continue;
                boolean hasVideo = false;
                for (JsonNode m : media) {
                    String type = m.path("type").asText("");
                    if ("video".equals(type) || "animated_gif".equals(type)) {
                        hasVideo = true;
                        break;
                    }
                }
                if (!hasVideo) continue;

                String id        = tweet.path("id_str").asText("");
                String text      = tweet.path("full_text").asText(tweet.path("text").asText(""));
                String screen    = tweet.path("user").path("screen_name").asText("unknown");
                String name      = tweet.path("user").path("name").asText("");
                String userId    = tweet.path("user").path("id_str").asText("");
                int likes        = tweet.path("favorite_count").asInt(0);
                int retweets     = tweet.path("retweet_count").asInt(0);
                String createdAt = parseDate(tweet.path("created_at").asText(""));
                String thumb     = media.get(0).path("media_url_https").asText(null);
                String tweetUrl  = "https://x.com/" + screen + "/status/" + id;

                if (id.isEmpty() || screen.equals("unknown")) continue;

                VideoPost post = new VideoPost(
                    id, tweetUrl, screen, name, userId,
                    text, null, extractTags(query), List.of(),
                    createdAt, null, thumb,
                    likes, retweets, 0, 0
                );
                post.setSource("twitter");
                post.setVideoUrl(tweetUrl);
                posts.add(post);
            }
        }
        return posts;
    }

    public List<VideoPost> getTrendingVideos(int limit) throws Exception {
        System.out.println("Fetching Twitter/X trending videos...");
        String guestToken;
        try {
            guestToken = getGuestToken();
        } catch (Exception e) {
            System.out.println("[Twitter] Guest token unavailable: " + e.getMessage() + " — skipping");
            return List.of();
        }

        List<VideoPost> all  = new ArrayList<>();
        Set<String>    seen = new HashSet<>();

        for (String query : QUERIES) {
            if (all.size() >= limit) break;
            try {
                for (VideoPost p : searchQuery(query, guestToken)) {
                    if (seen.add(p.getPostId())) all.add(p);
                }
                System.out.println("  " + query.split(" ")[0] + ": " + all.size() + " total so far");
                Thread.sleep(600);
            } catch (Exception e) {
                System.out.println("  [Twitter] query failed (" + query.split(" ")[0] + "): " + e.getMessage());
            }
        }

        List<VideoPost> result = all.stream()
            .sorted(Comparator.comparingInt(VideoPost::engagementScore).reversed())
            .limit(limit)
            .toList();
        System.out.println("Found " + result.size() + " Twitter video tweets.");
        return result;
    }

    /** Twitter date format: "Mon Jan 01 12:00:00 +0000 2024" */
    private static String parseDate(String twitterDate) {
        if (twitterDate == null || twitterDate.isEmpty()) return Instant.now().toString();
        try {
            DateTimeFormatter fmt = DateTimeFormatter.ofPattern(
                "EEE MMM dd HH:mm:ss Z yyyy", Locale.ENGLISH);
            return java.time.ZonedDateTime.parse(twitterDate, fmt).toInstant().toString();
        } catch (Exception e) {
            return Instant.now().toString();
        }
    }

    /** "#IPL filter:native_video" -> ["IPL"] */
    private static List<String> extractTags(String query) {
        List<String> tags = new ArrayList<>();
        for (String word : query.split(" ")) {
            if (word.startsWith("#")) tags.add(word.substring(1));
        }
        return tags;
    }
}
