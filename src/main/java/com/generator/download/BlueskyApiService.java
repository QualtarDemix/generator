package com.generator.download;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import com.generator.model.VideoPost;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.StreamSupport;

public class BlueskyApiService {

    // Public feeds to pull from — no auth required.
    // whats-hot is the global viral feed; the hashtag feeds are India-targeted.
    // Bluesky's searchPosts now requires auth (HTTP 403 without token), so we use getFeed.
    private static final List<String> FEED_URIS = List.of(
        "at://did:plc:z72i7hdynmk6r22z27h6tvur/app.bsky.feed.generator/whats-hot",
        "at://did:plc:z72i7hdynmk6r22z27h6tvur/app.bsky.feed.generator/with-friends"
    );

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public BlueskyApiService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    public List<VideoPost> getTop10ViralVideos() throws Exception {
        return getViralVideos(List.of(), 30);
    }

    public List<VideoPost> getViralVideos(int maxResults) throws Exception {
        return getViralVideos(List.of(), maxResults);
    }

    /** Fetches video posts from public Bluesky feeds. dailyQueries param is kept for API compat but unused
     *  since searchPosts requires auth — we use getFeed instead. */
    public List<VideoPost> getViralVideos(List<String> dailyQueries, int maxResults) throws Exception {
        System.out.println("Fetching Bluesky videos from public feeds...");

        List<VideoPost> all = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();

        for (String feedUri : FEED_URIS) {
            if (all.size() >= maxResults * 2) break;
            String cursor = null;
            int pages = 0;
            while (all.size() < maxResults * 2 && pages < 3) {
                try {
                    String encoded = URLEncoder.encode(feedUri, StandardCharsets.UTF_8);
                    String url = AppConfig.BLUESKY_API_BASE_URL
                        + "/app.bsky.feed.getFeed?feed=" + encoded + "&limit=50"
                        + (cursor != null ? "&cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8) : "");

                    Request request = new Request.Builder()
                        .url(url)
                        .header("User-Agent", "generator/1.0")
                        .get().build();

                    try (Response response = client.newCall(request).execute()) {
                        if (!response.isSuccessful()) {
                            System.out.println("  [Bluesky] feed HTTP " + response.code());
                            break;
                        }

                        JsonNode root = mapper.readTree(response.body().string());
                        JsonNode feed = root.get("feed");
                        if (feed == null || !feed.isArray() || feed.size() == 0) break;

                        for (JsonNode item : feed) {
                            JsonNode post = item.get("post");
                            if (post == null) continue;

                            String playlistUrl = extractVideoPlaylistUrl(post.get("embed"));
                            if (playlistUrl == null) continue;

                            String postId = extractPostId(post);
                            if (!seen.add(postId)) continue;

                            String postUri     = post.path("uri").asText("");
                            String handle      = post.path("author").path("handle").asText("unknown");
                            String displayName = post.path("author").path("displayName").asText("");
                            String did         = post.path("author").path("did").asText("");
                            JsonNode record    = post.path("record");
                            String text        = record.path("text").asText("");
                            String createdAt   = record.path("createdAt").asText("");
                            String altText     = record.path("embed").path("alt").asText(null);
                            List<String> tags  = extractHashtags(record.get("facets"));
                            List<String> langs = extractLangs(record.get("langs"));
                            String thumbnail   = extractThumbnailUrl(post.get("embed"));
                            int likes    = post.path("likeCount").asInt(0);
                            int reposts  = post.path("repostCount").asInt(0);
                            int replies  = post.path("replyCount").asInt(0);
                            int quotes   = post.path("quoteCount").asInt(0);

                            all.add(new VideoPost(postId, postUri, handle, displayName, did,
                                text, altText, tags, langs, createdAt, playlistUrl, thumbnail,
                                likes, reposts, replies, quotes));
                        }
                        cursor = root.path("cursor").asText(null);
                        pages++;
                        System.out.println("  [Bluesky] page " + pages + ": " + all.size() + " video posts so far");
                        Thread.sleep(300);
                        if (cursor == null || cursor.isEmpty()) break;
                    }
                } catch (Exception e) {
                    System.out.println("  [Bluesky] feed error: " + e.getMessage());
                    break;
                }
            }
        }

        System.out.println("Found " + all.size() + " Bluesky video posts.");
        return all.stream()
            .sorted(Comparator.comparingInt(VideoPost::engagementScore).reversed())
            .limit(maxResults)
            .toList();
    }

    private String extractVideoPlaylistUrl(JsonNode embed) {
        if (embed == null) return null;
        String type = embed.path("$type").asText("");
        if ("app.bsky.embed.video#view".equals(type)) {
            JsonNode playlist = embed.get("playlist");
            return (playlist != null && !playlist.isNull()) ? playlist.asText() : null;
        }
        if ("app.bsky.embed.recordWithMedia#view".equals(type)) {
            return extractVideoPlaylistUrl(embed.get("media"));
        }
        return null;
    }

    private String extractThumbnailUrl(JsonNode embed) {
        if (embed == null) return null;
        String type = embed.path("$type").asText("");
        if ("app.bsky.embed.video#view".equals(type)) {
            JsonNode thumb = embed.get("thumbnail");
            return (thumb != null && !thumb.isNull()) ? thumb.asText() : null;
        }
        if ("app.bsky.embed.recordWithMedia#view".equals(type)) {
            return extractThumbnailUrl(embed.get("media"));
        }
        return null;
    }

    private List<String> extractHashtags(JsonNode facets) {
        List<String> tags = new ArrayList<>();
        if (facets == null || !facets.isArray()) return tags;
        for (JsonNode facet : facets) {
            JsonNode features = facet.get("features");
            if (features == null) continue;
            for (JsonNode feature : features) {
                if ("app.bsky.richtext.facet#tag".equals(feature.path("$type").asText())) {
                    String tag = feature.path("tag").asText(null);
                    if (tag != null) tags.add(tag);
                }
            }
        }
        return tags;
    }

    private List<String> extractLangs(JsonNode langs) {
        if (langs == null || !langs.isArray()) return List.of();
        return StreamSupport.stream(langs.spliterator(), false)
            .map(JsonNode::asText).toList();
    }

    private String extractPostId(JsonNode post) {
        String uri = post.path("uri").asText("");
        int last = uri.lastIndexOf('/');
        return (last >= 0) ? uri.substring(last + 1) : String.valueOf(System.currentTimeMillis());
    }
}
