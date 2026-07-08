package com.generator.download;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.model.VideoPost;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.*;

/**
 * Fetches TikTok videos via fixed niche keyword search.
 * Two keywords per worker niche — enough to fill the pool without off-niche pollution.
 *
 * worker1 (Media Neutek — cricket):  "virat kohli ipl", "dhoni cricket"
 * worker2 (Lazy Ninja  — bhojpuri):  "bhojpuri", "bhojpuri song"
 * worker3 (Percolator  — cursed):    "haunted india ghost story", "india paranormal mystery"
 *
 * Requires:
 *   pip3 install TikTokApi
 *   python3 -m playwright install chromium
 * Script: tiktok_search.py (project root)
 */
public class TikTokApiService {

    // Fixed niche keywords — one set per worker niche, strictly on-niche.
    // Cricket keywords target FAN EDITS / ANALYSIS only — NOT broadcast match footage.
    // BCCI/JioStar/IPL aggressively Content-ID broadcast clips on YouTube → strike risk.
    // Fan tributes, funny moments and analysis are transformative and much safer to repost.
    private static final List<String> FIXED_KEYWORDS = List.of(
        "virat kohli fan edit",     // cricket  — worker1 — fan tributes, safe
        "cricket funny moments",    // cricket  — worker1 — fan compilations, safe
        "bhojpuri",                 // bhojpuri — worker2
        "bhojpuri song",            // bhojpuri — worker2
        "haunted india ghost story",// cursed   — worker3
        "india paranormal mystery"  // cursed   — worker3
    );

    private static final int MAX_PER_FIXED    = 20;  // 6 × 20 = 120 candidates
    private static final int MAX_PER_TRENDING = 20;  // unused — kept for compatibility
    private static final int MIN_DURATION_SECS = 30;
    private static final int MAX_DURATION_SECS = 90;
    private static final int MIN_VIEWS        = 100_000; // skip videos with confirmed < 100K plays

    private final ObjectMapper mapper;

    public TikTokApiService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public List<VideoPost> getTrendingVideos(List<String> ignored, int limit) throws Exception {
        return getTrendingVideos(limit);
    }

    public List<VideoPost> getTrendingVideos(int limit) throws Exception {
        String scriptDir = System.getProperty("user.dir");

        List<String> allKeywords = new ArrayList<>(FIXED_KEYWORDS);
        List<String> allTypes    = new ArrayList<>();
        for (int i = 0; i < FIXED_KEYWORDS.size(); i++) allTypes.add("fixed");

        System.out.println("=== TikTok keyword search ===");
        System.out.println("  Keywords: " + FIXED_KEYWORDS);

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
            "--max-duration",    String.valueOf(MAX_DURATION_SECS),
            "--min-views",       String.valueOf(MIN_VIEWS)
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
