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

    // Known news agency / commercial re-upload accounts — not original creators,
    // always English-language international news, irrelevant to our niche.
    private static final java.util.Set<String> BLOCKED_ACCOUNTS = java.util.Set.of(
        "cgtnnews", "cgtneurope", "cgtn", "odn", "wochit-entertainment", "wochit",
        "reuters", "afpnews", "apnews", "bbc", "skynews", "euronews",
        "newsy", "nexstar", "storyful", "jukin", "viralvideosuk",
        // Movie trailer / content farm accounts
        "moviesplanet0078655", "moviesplanet", "filmtrailer", "bollywoodtrailer"
    );

    // Evergreen base — sleaze/shock first (highest engagement), then politics.
    // Daily niche topics (from NicheTrendService) are prepended at runtime.
    private static final List<String> EVERGREEN = List.of(
        // Haryanvi stage dance — huge audience in north India
        "sapna choudhary dance",
        "haryanvi stage dance",
        "haryanvi dance arkestra",
        "anjali raghav dance",
        "pranjal dahiya dance",
        // Bhojpuri — massive Bihar/UP viewership
        "bhojpuri arkestra dance",
        "bhojpuri hot song dance",
        "bhojpuri stage show",
        "monalisa bhojpuri",
        "amrapali dubey dance",
        // Item numbers / Bollywood sleaze
        "bollywood item number",
        "item song dance",
        "nora fatehi dance",
        "hot saree dance",
        "rain dance india",
        // Shock / viral / desi
        "india viral video shocking",
        "india public fight video",
        "india road rage viral",
        "desi prank funny india",
        "india wedding dance viral",
        // Politics / outrage
        "modi viral",
        "india controversy viral",
        "bjp vs congress"
    );

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public DailymotionApiService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    public List<VideoPost> getTop10TrendingVideos() throws Exception {
        return getTrendingVideos(List.of(), 40);
    }

    /** Called with today's dynamic queries from Main. Falls back to evergreen if queries is empty. */
    public List<VideoPost> getTrendingVideos(List<String> dailyQueries, int limit) throws Exception {
        // Combine: daily trends first (more relevant today), then evergreen base
        List<String> queries = new ArrayList<>(dailyQueries);
        for (String e : EVERGREEN) {
            if (!queries.contains(e)) queries.add(e);
        }
        System.out.println("Fetching Dailymotion videos for " + queries.size() + " queries...");

        List<VideoPost> all = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();

        for (String query : queries) {
            if (all.size() >= limit) break;
            try {
                String encoded = java.net.URLEncoder.encode(query, java.nio.charset.StandardCharsets.UTF_8);
                // shorter_than / longer_than are in MINUTES (float), not seconds.
                // 90s = 1.5min, 5s = 0.08min. language=hi ensures Indian content.
                String url = API_BASE + "/videos?search=" + encoded
                    + "&sort=visited&language=hi&shorter_than=1.5&longer_than=0.08&limit=25&fields=" + FIELDS;

                Request request = new Request.Builder()
                    .url(url)
                    .header("User-Agent", "generator/1.0")
                    .get().build();

                try (Response response = client.newCall(request).execute()) {
                    if (!response.isSuccessful()) {
                        System.err.println("  [DM/" + query + "] HTTP " + response.code());
                        continue;
                    }
                    JsonNode root = mapper.readTree(response.body().string());
                    JsonNode list = root.get("list");
                    if (list == null || !list.isArray()) continue;

                    for (JsonNode item : list) {
                        String postId = item.path("id").asText("");
                        if (postId.isEmpty() || !seen.add(postId)) continue;

                        String title       = item.path("title").asText("");
                        String description = item.path("description").asText(null);
                        String username    = item.path("owner.username").asText("unknown");

                        // Skip known news agency re-uploaders
                        if (BLOCKED_ACCOUNTS.contains(username.toLowerCase())) continue;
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
                        all.add(post);
                    }
                    System.out.println("  [DM] \"" + query + "\": " + all.size() + " total so far");
                    Thread.sleep(500);
                }
            } catch (Exception e) {
                System.err.println("  [DM] query failed (\"" + query + "\"): " + e.getMessage());
            }
        }

        List<VideoPost> result = all.stream()
            .sorted(java.util.Comparator.comparingInt(VideoPost::getViews).reversed())
            .limit(limit)
            .toList();
        System.out.println("Found " + result.size() + " Dailymotion Indian dance videos.");
        return result;
    }

    private List<String> extractTags(JsonNode tagsNode) {
        if (tagsNode == null || !tagsNode.isArray()) return List.of();
        return StreamSupport.stream(tagsNode.spliterator(), false)
            .map(JsonNode::asText).toList();
    }
}
