package com.generator.download;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.model.VideoPost;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.*;

/**
 * Fetches TikTok videos via blended keyword search:
 *   - 4 fixed viral Indian niches (always)
 *   - Top 3 trending TODAY from Google Trends (India + Global)
 *   - Top 2 trending THIS WEEK from Google Trends (India + Global)
 *
 * Requires:
 *   pip3 install TikTokApi pytrends
 *   python3 -m playwright install chromium
 * Scripts: tiktok_search.py, google_trends.py (project root)
 */
public class TikTokApiService {

    // Fixed niche keywords — always searched regardless of trends
    private static final List<String> FIXED_KEYWORDS = List.of(
        "bhojpuri",
        "haryanvi dance",
        "india cricket viral",
        "india funny video"
    );

    private static final int MAX_PER_FIXED    = 20;  // 4 × 20 = 80
    private static final int MAX_PER_TRENDING = 20;  // up to 5 trending × 20 = 100
    private static final int MIN_DURATION_SECS = 30;
    private static final int MAX_DURATION_SECS = 90;

    // Trending: take top N from today and week
    private static final int TOP_TODAY = 3;
    private static final int TOP_WEEK  = 2;

    private final ObjectMapper mapper;

    public TikTokApiService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * @param ytTopics YouTube India trending topics from {@link com.generator.service.YouTubeTrendService}.
     *                 Top 3 are injected as {@code yt_trending} keywords alongside Google Trends.
     *                 Pass {@code List.of()} if unavailable.
     */
    public List<VideoPost> getTrendingVideos(List<String> ytTopics, int limit) throws Exception {
        String scriptDir = System.getProperty("user.dir");

        // ── Step 1: fetch Google Trends ────────────────────────────────────
        List<String> todayTerms = new ArrayList<>();
        List<String> weekTerms  = new ArrayList<>();
        try {
            fetchGoogleTrends(scriptDir, todayTerms, weekTerms);
        } catch (Exception e) {
            System.err.println("  [trends] Failed to fetch Google Trends: " + e.getMessage() + " — using fixed keywords only");
        }

        // ── Step 2: build blended keyword list ────────────────────────────
        List<String> allKeywords = new ArrayList<>();
        List<String> allTypes    = new ArrayList<>();

        for (String kw : FIXED_KEYWORDS) {
            allKeywords.add(kw);
            allTypes.add("fixed");
        }
        // YouTube India trending topics — injected before Google Trends (most video-platform-specific signal)
        for (int i = 0; i < Math.min(3, ytTopics.size()); i++) {
            allKeywords.add(ytTopics.get(i));
            allTypes.add("yt_trending");
        }
        for (int i = 0; i < Math.min(TOP_TODAY, todayTerms.size()); i++) {
            allKeywords.add(todayTerms.get(i));
            allTypes.add("trending_today");
        }
        for (int i = 0; i < Math.min(TOP_WEEK, weekTerms.size()); i++) {
            allKeywords.add(weekTerms.get(i));
            allTypes.add("trending_week");
        }

        System.out.println("=== TikTok keyword search ===");
        System.out.println("  Fixed:          " + FIXED_KEYWORDS);
        if (!ytTopics.isEmpty())
            System.out.println("  YT trending:    " + ytTopics.subList(0, Math.min(3, ytTopics.size())));
        if (!todayTerms.isEmpty())
            System.out.println("  Trending today: " + todayTerms.subList(0, Math.min(TOP_TODAY, todayTerms.size())));
        if (!weekTerms.isEmpty())
            System.out.println("  Trending week:  " + weekTerms.subList(0, Math.min(TOP_WEEK, weekTerms.size())));

        // ── Step 3: run tiktok_search.py with blended keywords ─────────────
        String kwArg   = String.join(",", allKeywords);
        String typeArg = String.join(",", allTypes);

        // Per-keyword limits: trending keywords get same count as fixed
        // (all MAX_PER_TRENDING since fixed ones are fewer but quality)
        List<String> cmd = List.of(
            resolvePython(),
            scriptDir + "/tiktok_search.py",
            "--keywords",        kwArg,
            "--keyword-types",   typeArg,
            "--max-per-keyword", String.valueOf(MAX_PER_TRENDING),
            "--min-duration",    String.valueOf(MIN_DURATION_SECS),
            "--max-duration",    String.valueOf(MAX_DURATION_SECS)
        );

        Process process = new ProcessBuilder(cmd)
            .redirectErrorStream(false)
            .start();

        Thread stderrThread = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
                String line;
                while ((line = r.readLine()) != null)
                    System.err.println("  [tiktok_search] " + line);
            } catch (Exception ignored) {}
        });
        stderrThread.setDaemon(true);
        stderrThread.start();

        List<VideoPost> all  = new ArrayList<>();
        Set<String>     seen = new HashSet<>();

        try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || !line.startsWith("{")) continue;
                try {
                    JsonNode v = mapper.readTree(line);

                    String id       = v.path("id").asText("");
                    String author   = v.path("author").asText("");
                    String display  = v.path("displayName").asText(author);
                    String pageUrl  = v.path("pageUrl").asText("");
                    String desc     = v.path("desc").asText("").trim();
                    int    duration = v.path("duration").asInt(0);
                    int    views    = v.path("views").asInt(0);
                    int    likes    = v.path("likes").asInt(0);
                    String coverUrl = v.path("coverUrl").asText("");
                    String keyword  = v.path("keyword").asText("");
                    String kwType   = v.path("keywordType").asText("fixed");

                    if (id.isEmpty() || pageUrl.isEmpty()) continue;
                    if (!seen.add(id)) continue;

                    List<String> tags = new ArrayList<>();
                    JsonNode tagsNode = v.path("tags");
                    if (tagsNode.isArray())
                        for (JsonNode t : tagsNode) {
                            String tag = t.asText("").trim();
                            if (!tag.isEmpty()) tags.add(tag);
                        }

                    VideoPost post = new VideoPost(
                        id, pageUrl, author, display, author,
                        desc, desc.isEmpty() ? null : desc, tags, List.of(),
                        "", null, coverUrl.isEmpty() ? null : coverUrl,
                        likes, 0, 0, 0
                    );
                    post.setSource("tiktok");
                    post.setVideoUrl(pageUrl);
                    post.setDuration(duration);
                    post.setViews(views);
                    // Tag with discovery source so it's stored in metadata
                    String via = keyword.isEmpty() ? kwType : keyword + " [" + kwType + "]";
                    post.setDiscoveredVia(via);
                    all.add(post);
                } catch (Exception ignored) {}
            }
        }

        process.waitFor(300, java.util.concurrent.TimeUnit.SECONDS);
        process.destroyForcibly();

        all.sort(Comparator.comparingInt(VideoPost::getViews).reversed());
        List<VideoPost> result = all.subList(0, Math.min(all.size(), limit));
        System.out.println("Found " + all.size() + " unique TikTok videos across " + allKeywords.size() + " keywords → top " + result.size());
        return result;
    }

    /**
     * Runs google_trends.py and populates todayTerms / weekTerms.
     * Fails silently — caller falls back to fixed keywords only.
     */
    private void fetchGoogleTrends(String scriptDir, List<String> todayOut, List<String> weekOut) throws Exception {
        System.out.println("  [trends] Fetching Google Trends (India + Global)...");
        List<String> cmd = List.of(resolvePython(), scriptDir + "/google_trends.py");
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(false).start();

        Thread errThread = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getErrorStream()))) {
                String line;
                while ((line = r.readLine()) != null)
                    System.err.println("  [google_trends] " + line);
            } catch (Exception ignored) {}
        });
        errThread.setDaemon(true);
        errThread.start();

        String output = "";
        try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            output = sb.toString().trim();
        }
        proc.waitFor(60, java.util.concurrent.TimeUnit.SECONDS);
        proc.destroyForcibly();

        if (output.isEmpty()) return;
        JsonNode root = mapper.readTree(output);

        JsonNode todayNode = root.path("today");
        if (todayNode.isArray())
            for (JsonNode t : todayNode) {
                String term = t.asText("").trim();
                if (!term.isEmpty()) todayOut.add(term);
            }

        JsonNode weekNode = root.path("week");
        if (weekNode.isArray())
            for (JsonNode t : weekNode) {
                String term = t.asText("").trim();
                if (!term.isEmpty()) weekOut.add(term);
            }

        System.out.println("  [trends] Today: " + todayOut.size() + " terms, Week: " + weekOut.size() + " terms");
    }

    private static String resolvePython() {
        for (String path : new String[]{
            "/opt/homebrew/bin/python3",
            "/usr/local/bin/python3",
            "/usr/bin/python3"
        }) {
            if (new java.io.File(path).canExecute()) return path;
        }
        return "python3";
    }
}
