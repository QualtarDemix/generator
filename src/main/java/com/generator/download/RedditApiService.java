package com.generator.download;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.model.VideoPost;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class RedditApiService {

    // RSS feed — no auth required, no reCAPTCHA, just works
    private static final String BASE_URL  = "https://www.reddit.com/r/%s/top.rss?t=day&limit=25";
    private static final String USER_AGENT = "desktop:com.generator.viral-downloader:v1.0 (by /u/Adorable_Sky4261)";

    // Subreddits ordered by priority for Indian male 18-30 subscriber growth.
    // Focused on top 4 categories: cricket, comedy/roast-bait, India desi, global viral.
    // (Haryanvi/Bhojpuri and Bollywood content is sourced via Twitter — barely exists on Reddit)
    private static final List<String> SUBREDDITS = List.of(
        // #2 Cricket — fastest subscribe trigger in India
        "cricket", "CricketShitpost",
        // #3 Comedy / roast-bait — what CarryMinati's audience shares
        "PublicFreakout", "funny", "facepalm", "WTF",
        "Unexpected", "maybemaybemaybe", "WatchPeopleDieInside",
        // India desi — core audience
        "india", "dankinindia", "IndianStreetBets",
        // Global viral — Indian youth follows international trends heavily
        "nextfuckinglevel", "interestingasfuck", "HumansBeingBros",
        // Sports beyond cricket — growing with Indian males
        "soccer", "MMA", "SquaredCircle"
    );

    // Matches the [link] anchor in RSS HTML content after XML entity decoding
    private static final Pattern LINK_PATTERN = Pattern.compile(
        "href=\"(https?://[^\"]+)\"[^>]*>\\[link\\]", Pattern.CASE_INSENSITIVE
    );

    private final OkHttpClient client;

    public RedditApiService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
    }

    public List<VideoPost> getTrendingVideos(int limit) throws Exception {
        List<VideoPost> all = new ArrayList<>();
        System.out.println("Fetching Reddit trending videos (RSS)...");

        for (String subreddit : SUBREDDITS) {
            if (all.size() >= limit) break;
            try {
                List<VideoPost> posts = fetchSubreddit(subreddit);
                all.addAll(posts);
                System.out.println("  r/" + subreddit + ": " + posts.size() + " video(s)");
                Thread.sleep(3000);
            } catch (Exception e) {
                System.err.println("  r/" + subreddit + ": error — " + e.getMessage());
            }
        }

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
                System.err.println("Reddit RSS error for r/" + subreddit + ": " + response.code());
                return List.of();
            }

            String body = response.body().string();
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc = builder.parse(new InputSource(new StringReader(body)));

            NodeList entries = doc.getElementsByTagName("entry");
            List<VideoPost> posts = new ArrayList<>();

            for (int i = 0; i < entries.getLength(); i++) {
                Element entry = (Element) entries.item(i);

                String rawId   = tagText(entry, "id");
                String postId  = rawId.startsWith("t3_") ? rawId.substring(3) : rawId;
                String title   = tagText(entry, "title");
                String postUrl = linkHref(entry);
                String content = tagText(entry, "content");
                String published = tagText(entry, "published");
                String author  = authorName(entry);
                String thumb   = mediaThumbnail(entry);

                if (postId.isEmpty() || postUrl.isEmpty()) continue;

                // Extract the [link] URL from RSS HTML content
                String linkedUrl = extractLink(content);
                // Only native Reddit-hosted videos (v.redd.it)
                if (linkedUrl == null || !linkedUrl.contains("v.redd.it")) continue;

                // RSS is already sorted top-descending; use position as rank score
                VideoPost post = new VideoPost(
                    postId, postUrl, author, author, subreddit,
                    title, "r/" + subreddit,
                    List.of(subreddit), List.of(), published,
                    null, thumb,
                    entries.getLength() - i, 0, 0, 0
                );
                post.setSource("reddit");
                // Use the post permalink — yt-dlp resolves v.redd.it audio+video via the post page
                post.setVideoUrl(postUrl);
                posts.add(post);
            }
            return posts;
        }
    }

    private String extractLink(String html) {
        if (html == null) return null;
        Matcher m = LINK_PATTERN.matcher(html);
        return m.find() ? m.group(1) : null;
    }

    private String tagText(Element parent, String tag) {
        NodeList nodes = parent.getElementsByTagName(tag);
        return nodes.getLength() == 0 ? "" : nodes.item(0).getTextContent().trim();
    }

    private String linkHref(Element entry) {
        NodeList links = entry.getElementsByTagName("link");
        for (int i = 0; i < links.getLength(); i++) {
            Element link = (Element) links.item(i);
            String href = link.getAttribute("href");
            if (!href.isEmpty()) return href;
        }
        return "";
    }

    private String authorName(Element entry) {
        NodeList authors = entry.getElementsByTagName("author");
        if (authors.getLength() == 0) return "unknown";
        NodeList names = ((Element) authors.item(0)).getElementsByTagName("name");
        if (names.getLength() == 0) return "unknown";
        String name = names.item(0).getTextContent().trim();
        return name.startsWith("/u/") ? name.substring(3) : name;
    }

    private String mediaThumbnail(Element entry) {
        NodeList nodes = entry.getElementsByTagNameNS("http://search.yahoo.com/mrss/", "thumbnail");
        if (nodes.getLength() > 0) return ((Element) nodes.item(0)).getAttribute("url");
        return null;
    }
}
