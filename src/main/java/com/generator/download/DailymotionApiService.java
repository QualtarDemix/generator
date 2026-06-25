package com.generator.download;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.model.VideoPost;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.BufferedReader;
import java.io.InputStreamReader;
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

    // How many trending terms to inject (same ratio as TikTok)
    private static final int TOP_TODAY = 3;
    private static final int TOP_WEEK  = 2;

    public List<VideoPost> getTop10TrendingVideos() throws Exception {
        return getTrendingVideos(List.of(), 40);
    }

    /**
     * Fetch Dailymotion candidates with Google Trends + YouTube India trending blending.
     * Order: YT trending → Google Trends today → Google Trends week → EVERGREEN fixed.
     * Each video is tagged with discoveredVia = "query [type]" for niche routing.
     *
     * @param ytTopics YouTube India trending topics from {@link com.generator.service.YouTubeTrendService}.
     *                 Top 3 are prepended as {@code yt_trending} queries. Pass {@code List.of()} if unavailable.
     */
    public List<VideoPost> getTrendingVideos(List<String> ytTopics, int limit) throws Exception {
        // ── Step 1: Google Trends ──────────────────────────────────────────
        List<String> todayTerms = new ArrayList<>();
        List<String> weekTerms  = new ArrayList<>();
        try {
            fetchGoogleTrends(todayTerms, weekTerms);
        } catch (Exception e) {
            System.err.println("  [DM/trends] Failed: " + e.getMessage() + " — using evergreen only");
        }

        // ── Step 2: blended query list (YT trending first, then Google Trends, then evergreen) ──
        // Map preserves insertion order and avoids duplicates
        Map<String, String> queryToType = new LinkedHashMap<>();
        for (int i = 0; i < Math.min(3, ytTopics.size()); i++)
            queryToType.put(ytTopics.get(i), "yt_trending");
        for (int i = 0; i < Math.min(TOP_TODAY, todayTerms.size()); i++)
            queryToType.putIfAbsent(todayTerms.get(i), "trending_today");
        for (int i = 0; i < Math.min(TOP_WEEK, weekTerms.size()); i++)
            queryToType.putIfAbsent(weekTerms.get(i), "trending_week");
        for (String e : EVERGREEN)
            queryToType.putIfAbsent(e, "fixed");

        System.out.println("=== Dailymotion keyword search ===");
        System.out.println("  Fixed evergreen:  " + EVERGREEN.size() + " queries");
        if (!ytTopics.isEmpty())
            System.out.println("  YT trending:      " + ytTopics.subList(0, Math.min(3, ytTopics.size())));
        if (!todayTerms.isEmpty())
            System.out.println("  Trending today:   " + todayTerms.subList(0, Math.min(TOP_TODAY, todayTerms.size())));
        if (!weekTerms.isEmpty())
            System.out.println("  Trending week:    " + weekTerms.subList(0, Math.min(TOP_WEEK, weekTerms.size())));
        System.out.println("  Total queries:    " + queryToType.size());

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
                    + "&sort=visited&language=hi&shorter_than=1.5&longer_than=0.5&limit=25&fields=" + FIELDS;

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

    // ── Google Trends (same google_trends.py as TikTok pipeline) ─────────────

    private void fetchGoogleTrends(List<String> todayOut, List<String> weekOut) throws Exception {
        System.out.println("  [DM/trends] Fetching Google Trends (India + Global)...");
        String scriptDir = System.getProperty("user.dir");
        List<String> cmd = List.of(resolvePython(), scriptDir + "/google_trends.py");
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(false).start();

        Thread errThread = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getErrorStream()))) {
                String line; while ((line = r.readLine()) != null)
                    System.err.println("  [DM/google_trends] " + line);
            } catch (Exception ignored) {}
        });
        errThread.setDaemon(true); errThread.start();

        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
            String line; while ((line = r.readLine()) != null) sb.append(line);
        }
        proc.waitFor(60, java.util.concurrent.TimeUnit.SECONDS);
        proc.destroyForcibly();

        String output = sb.toString().trim();
        if (output.isEmpty()) return;

        JsonNode root = mapper.readTree(output);
        for (JsonNode t : root.path("today")) { String s = t.asText("").trim(); if (!s.isEmpty()) todayOut.add(s); }
        for (JsonNode t : root.path("week"))  { String s = t.asText("").trim(); if (!s.isEmpty()) weekOut.add(s); }
        System.out.println("  [DM/trends] Today: " + todayOut.size() + " terms, Week: " + weekOut.size() + " terms");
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
