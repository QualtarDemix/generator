package com.generator.download;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.model.VideoPost;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.*;

/**
 * Fetches viral Indian Instagram Reels via yt-dlp by scraping hashtag explore pages.
 * Query-driven — same trending topics used for Dailymotion/TikTok are passed in.
 *
 * Note: Instagram may rate-limit unauthenticated yt-dlp. If all tags return 0,
 * add --cookies-from-browser chrome to the cmd list below.
 */
public class InstagramReelService {

    private static final List<String> EVERGREEN = List.of(
        "haryanvidance", "sapnachaudhary", "bhojpurisong",
        "bhojpuriarkestra", "itemsong", "desidance",
        "indiandance", "bollywooddance", "desiviralvideo",
        "indiaviralvideo", "indiangirl", "desigirl"
    );

    private static final int REELS_PER_TAG   = 10;
    private static final int MAX_DURATION_SECS = 90;
    private static final int MIN_VIEWS         = 100_000;

    private final ObjectMapper mapper;

    public InstagramReelService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public List<VideoPost> getTrendingVideos(List<String> dailyQueries, int limit) throws Exception {
        List<String> hashtags = new ArrayList<>();
        for (String q : dailyQueries) {
            String tag = q.replaceAll("[^a-zA-Z0-9\\u0900-\\u097F]", "").toLowerCase();
            if (tag.length() >= 3) hashtags.add(tag);
        }
        for (String e : EVERGREEN) {
            if (!hashtags.contains(e)) hashtags.add(e);
        }

        System.out.println("Fetching Instagram Reels for " + hashtags.size() + " hashtags...");

        List<VideoPost> all  = new ArrayList<>();
        Set<String>     seen = new HashSet<>();

        for (String tag : hashtags) {
            if (all.size() >= limit) break;
            try {
                List<VideoPost> posts = fetchHashtag(tag);
                for (VideoPost p : posts) {
                    if (seen.add(p.getPostId())) all.add(p);
                }
                System.out.println("  #" + tag + ": " + posts.size() + " reel(s) — total " + all.size());
            } catch (Exception e) {
                System.err.println("  #" + tag + ": error — " + e.getMessage());
            }
        }

        List<VideoPost> result = all.subList(0, Math.min(all.size(), limit));
        System.out.println("Found " + result.size() + " Instagram Reels.");
        return result;
    }

    private List<VideoPost> fetchHashtag(String hashtag) throws Exception {
        String url = "https://www.instagram.com/explore/tags/" + hashtag + "/";

        List<String> cmd = List.of(
            resolveBin("yt-dlp"),
            "--skip-download",
            "--dump-json",
            "--playlist-items", "1-" + REELS_PER_TAG,
            "--no-warnings",
            url
        );

        Process process = new ProcessBuilder(cmd)
            .redirectErrorStream(false)
            .start();

        List<VideoPost> posts = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = r.readLine()) != null) {
                try {
                    JsonNode v      = mapper.readTree(line);
                    String id       = v.path("id").asText("");
                    String title    = v.path("title").asText("").trim();
                    String videoUrl = v.path("webpage_url").asText("");
                    int    duration = v.path("duration").asInt(0);
                    int    viewCount= v.path("view_count").asInt(0);
                    int    likeCount= v.path("like_count").asInt(0);
                    String uploader = v.path("uploader").asText(hashtag);
                    String desc     = v.path("description").asText("").trim();

                    if (id.isEmpty() || videoUrl.isEmpty()) continue;
                    if (duration > MAX_DURATION_SECS) continue;
                    if (viewCount > 0 && viewCount < MIN_VIEWS) continue;

                    List<String> tags = new ArrayList<>();
                    JsonNode tagsNode = v.path("tags");
                    if (tagsNode.isArray()) {
                        for (JsonNode t : tagsNode) {
                            String tag = t.asText("").trim();
                            if (!tag.isEmpty()) tags.add(tag);
                        }
                    }
                    if (tags.isEmpty()) {
                        for (String word : (title + " " + desc).split("\\s+")) {
                            if (word.startsWith("#") && word.length() > 1) tags.add(word.substring(1));
                        }
                    }

                    String text = (!desc.isEmpty() && desc.length() > title.length()) ? desc : title;

                    VideoPost post = new VideoPost(
                        id, videoUrl, hashtag, uploader, hashtag,
                        text, desc.isEmpty() ? null : desc, tags, List.of(),
                        "", null, null,
                        likeCount, 0, 0, 0
                    );
                    post.setSource("instagram");
                    post.setVideoUrl(videoUrl);
                    post.setDuration(duration);
                    post.setViews(viewCount);
                    posts.add(post);
                } catch (Exception ignored) {}
            }
        }

        process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS);
        process.destroyForcibly();
        return posts;
    }

    private static String resolveBin(String name) {
        for (String prefix : new String[]{"/opt/homebrew/bin/", "/usr/local/bin/"}) {
            java.io.File f = new java.io.File(prefix + name);
            if (f.canExecute()) return f.getAbsolutePath();
        }
        return name;
    }
}
