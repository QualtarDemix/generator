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

public class RedditApiService {

    private static final String BASE_URL  = "https://www.reddit.com/r/%s/top.json?t=day&limit=25";
    private static final String USER_AGENT = "java:com.generator.viral-downloader:v1.0";

    // Subreddits with consistently viral, safe-for-work video content
    private static final List<String> SUBREDDITS = List.of(
        "videos", "nextfuckinglevel", "PublicFreakout",
        "interestingasfuck", "Unexpected", "maybemaybemaybe",
        "AnimalsBeingBros", "WatchPeopleDieInside"
    );

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public RedditApiService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    public List<VideoPost> getTrendingVideos(int limit) throws Exception {
        List<VideoPost> all = new ArrayList<>();
        System.out.println("Fetching Reddit trending videos...");

        for (String subreddit : SUBREDDITS) {
            if (all.size() >= limit) break;
            try {
                List<VideoPost> posts = fetchSubreddit(subreddit);
                all.addAll(posts);
                System.out.println("  r/" + subreddit + ": " + posts.size() + " video(s)");
                Thread.sleep(1200); // Reddit rate limit: ~1 req/sec unauthenticated
            } catch (Exception e) {
                System.err.println("  r/" + subreddit + ": error — " + e.getMessage());
            }
        }

        // Sort by engagement (score + comments) descending
        all.sort((a, b) -> Integer.compare(b.engagementScore(), a.engagementScore()));
        List<VideoPost> result = all.subList(0, Math.min(all.size(), limit));
        System.out.println("Found " + result.size() + " trending Reddit videos.");
        return result;
    }

    private List<VideoPost> fetchSubreddit(String subreddit) throws Exception {
        String url = String.format(BASE_URL, subreddit);
        Request request = new Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get().build();

        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                System.err.println("Reddit API error for r/" + subreddit + ": " + response.code());
                return List.of();
            }

            JsonNode root    = mapper.readTree(response.body().string());
            JsonNode children = root.path("data").path("children");
            if (!children.isArray()) return List.of();

            List<VideoPost> posts = new ArrayList<>();
            for (JsonNode child : children) {
                JsonNode data = child.path("data");

                // Only native Reddit-hosted videos; skip NSFW
                if (!data.path("is_video").asBoolean(false)) continue;
                if (data.path("over_18").asBoolean(false)) continue;

                String postId     = data.path("id").asText("");
                String title      = data.path("title").asText("");
                String author     = data.path("author").asText("unknown");
                String permalink  = data.path("permalink").asText("");
                String videoUrl   = data.path("url").asText(""); // v.redd.it URL
                String thumbnail  = data.path("thumbnail").asText(null);
                int    score      = data.path("score").asInt(0);
                int    comments   = data.path("num_comments").asInt(0);
                int    crossposts = data.path("num_crossposts").asInt(0);
                long   created    = data.path("created_utc").asLong(0);
                String createdAt  = created > 0 ? Instant.ofEpochSecond(created).toString() : "";
                int    duration   = data.path("media").path("reddit_video").path("duration").asInt(0);

                if (postId.isEmpty() || videoUrl.isEmpty()) continue;

                String postUri = "https://www.reddit.com" + permalink;

                VideoPost post = new VideoPost(
                    postId, postUri, author, author, subreddit,
                    title, "r/" + subreddit,
                    List.of(subreddit), List.of(), createdAt,
                    null, thumbnail,
                    score, crossposts, comments, 0
                );
                post.setSource("reddit");
                post.setVideoUrl(videoUrl);
                post.setDuration(duration);
                posts.add(post);
            }
            return posts;
        }
    }
}
