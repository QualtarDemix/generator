package com.generator.download;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.model.VideoPost;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
        "moviesplanet0078655", "moviesplanet", "filmtrailer", "bollywoodtrailer",
        "sschanal",                    // Bollywood movie content farm
        "sajokes",                     // Movie content farm
        "naatdawat",                   // Adult streaming (Ullu) trailers
        // Ringtone spam accounts — zero value, off-niche
        "loveislife15dec", "sumitmunda889", "purustamyadav",
        // Cricket broadcast rights holders — BCCI/IPL/JioStar/JioCinema enforce aggressively.
        // Reposting their content causes Content ID claims and YouTube copyright strikes.
        "bcci", "ipl", "iplt20", "jiostar", "jiocinema", "jiohotstar", "hotstar",
        "starsports", "star-sports", "starsportsindia", "cricbuzz", "espncricinfo",
        "willowcricket", "willowtv", "skysporthd", "tensporthd", "tensports",
        "sonyliv", "sonyten", "cricketaustralia", "ecb", "pcbofficial", "pcb",
        "wicb", "windiescricket", "zimbabwecricket", "afghanistancricket",
        "iccofficial", "icc-cricket", "icc"
    );

    // Dailymotion only works for Bhojpuri — cricket/cursed searches return news/TV serials.
    // Worker1 and Worker3 rely exclusively on TikTok.
    private static final List<String> EVERGREEN = List.of(
        "bhojpuri arkestra dance",
        "bhojpuri stage show",
        "bhojpuri folk song",
        "khesari lal yadav",
        "pawan singh bhojpuri"
    );

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public DailymotionApiService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    // How many trending terms to inject (same ratio as TikTok)
    private static final int TOP_TODAY  = 3;
    private static final int TOP_WEEK   = 2;
    private static final int MIN_VIEWS  = 50_000; // skip Dailymotion videos with < 50K lifetime views

    public List<VideoPost> getTop10TrendingVideos() throws Exception {
        return getTrendingVideos(List.of(), 40);
    }

    public List<VideoPost> getTrendingVideos(List<String> ignored, int limit) throws Exception {
        return getTrendingVideos(limit);
    }

    public List<VideoPost> getTrendingVideos(int limit) throws Exception {
        Map<String, String> queryToType = new LinkedHashMap<>();
        for (String e : EVERGREEN) queryToType.put(e, "fixed");

        System.out.println("=== Dailymotion keyword search ===");
        System.out.println("  Queries: " + EVERGREEN);

        // ── Step 3: search each query ──────────────────────────────────────
        List<VideoPost> all = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();

        for (Map.Entry<String, String> entry : queryToType.entrySet()) {
            if (all.size() >= limit * 3) break; // generous buffer before final sort
            String query = entry.getKey();
            String type  = entry.getValue();
            try {
                String encoded = java.net.URLEncoder.encode(query, java.nio.charset.StandardCharsets.UTF_8);
                // shorter_than/longer_than are in MINUTES. 90s=1.5min, 5s=0.08min.
                // language=hi ensures Indian content without over-filtering.
                String url = API_BASE + "/videos?search=" + encoded
                    + "&sort=visited&language=hi&shorter_than=1.5&longer_than=0.5&limit=50&fields=" + FIELDS;

                Request request = new Request.Builder()
                    .url(url).header("User-Agent", "generator/1.0").get().build();

                try (Response response = client.newCall(request).execute()) {
                    if (!response.isSuccessful()) {
                        System.err.println("  [DM/" + query + "] HTTP " + response.code());
                        continue;
                    }
                    JsonNode root = mapper.readTree(response.body().string());
                    JsonNode list = root.get("list");
                    if (list == null || !list.isArray()) continue;

                    int added = 0;
                    for (JsonNode item : list) {
                        String postId = item.path("id").asText("");
                        if (postId.isEmpty() || !seen.add(postId)) continue;

                        String username = item.path("owner.username").asText("unknown");
                        if (BLOCKED_ACCOUNTS.contains(username.toLowerCase())) continue;

                        String title       = item.path("title").asText("");
                        String description = item.path("description").asText(null);
                        String screenName  = item.path("owner.screenname").asText("");
                        String ownerId     = item.path("owner.id").asText("");
                        String videoUrl    = item.path("url").asText("");
                        String thumbnail   = item.path("thumbnail_720_url").asText(null);
                        String language    = item.path("language").asText(null);
                        int    likes       = item.path("likes_total").asInt(0);
                        int    comments    = item.path("comments_total").asInt(0);
                        int    views       = item.path("views_total").asInt(0);
                        if (views > 0 && views < MIN_VIEWS) continue;
                        int    duration    = item.path("duration").asInt(0);
                        long   createdEpoch = item.path("created_time").asLong(0);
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
                        post.setDiscoveredVia(query + " [" + type + "]");
                        all.add(post);
                        added++;
                    }
                    System.out.println("  [DM] \"" + query + "\" [" + type + "]: +" + added + " → " + all.size() + " total");
                    Thread.sleep(400);
                }
            } catch (Exception e) {
                System.err.println("  [DM] query failed (\"" + query + "\"): " + e.getMessage());
            }
        }

        List<VideoPost> result = all.stream()
            .sorted(java.util.Comparator.comparingInt(VideoPost::getViews).reversed())
            .limit(limit)
            .toList();
        System.out.println("[DM] Done — " + result.size() + " candidates (sorted by views).");
        return result;
    }

    private static String resolvePython() {
        for (String p : new String[]{"/opt/homebrew/bin/python3", "/usr/local/bin/python3", "/usr/bin/python3"})
            if (new java.io.File(p).canExecute()) return p;
        return "python3";
    }

    private List<String> extractTags(JsonNode tagsNode) {
        if (tagsNode == null || !tagsNode.isArray()) return List.of();
        return StreamSupport.stream(tagsNode.spliterator(), false)
            .map(JsonNode::asText).toList();
    }
}
