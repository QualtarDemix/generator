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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class RedditApiService {

    // RSS feed — no auth required, no reCAPTCHA, just works
    private static final String BASE_URL  = "https://www.reddit.com/r/%s/top.rss?t=day&limit=25";
    private static final String USER_AGENT = "desktop:com.generator.viral-downloader:v1.0 (by /u/Adorable_Sky4261)";

    // What Indian males actually watch: sleaze first, cheap outrage second, news last.
    private static final List<String> SUBREDDITS = List.of(
        // Sleaze / provocative dance — top priority, maximum clicks
        "BollywoodHot",
        "IndianActresses",
        "BollywoodMastizaade",
        "HaryanviSong",
        "BhojpuriSong",
        // Shock & outrage — fights, police, viral incidents
        "WTFIndia",
        "PublicFreakout",
        "dankinindia",
        // Cheap politics — controversy, not serious news
        "IndiaSpeaks",
        "unitedstatesofindia",
        "india"
    );

    // Matches the [link] anchor in RSS HTML content after XML entity decoding
    private static final Pattern LINK_PATTERN = Pattern.compile(
        "href=\"(https?://[^\"]+)\"[^>]*>\\[link\\]", Pattern.CASE_INSENSITIVE
    );

    // Hashtag pattern — explicit #tags in post titles
    private static final Pattern HASHTAG_PATTERN = Pattern.compile("#(\\w+)");

    // Base tags per subreddit — always included regardless of title
    private static final Map<String, List<String>> SUBREDDIT_TAGS = Map.ofEntries(
        Map.entry("india",               List.of("India", "IndiaNews", "Viral", "Indian")),
        Map.entry("IndiaSpeaks",         List.of("India", "IndianPolitics", "BJP", "Congress")),
        Map.entry("unitedstatesofindia", List.of("India", "IndianPolitics", "Viral")),
        Map.entry("WTFIndia",            List.of("ViralIndia", "India", "Shocking", "WTF")),
        Map.entry("PublicFreakout",      List.of("Viral", "Shocking", "India")),
        Map.entry("dankinindia",         List.of("Desi", "India", "Viral", "Funny")),
        Map.entry("BollywoodHot",        List.of("Bollywood", "BollywoodHot", "IndianActress")),
        Map.entry("IndianActresses",     List.of("IndianActress", "Bollywood", "Viral")),
        Map.entry("BollywoodMastizaade", List.of("Bollywood", "Hot", "Desi", "ItemSong")),
        Map.entry("HaryanviSong",        List.of("HaryanviSong", "HaryanviDance", "Desi")),
        Map.entry("BhojpuriSong",        List.of("BhojpuriSong", "Bhojpuri", "Desi"))
    );

    // Keyword → hashtag(s): if the post title contains the keyword, add these tags
    private static final Map<String, List<String>> KEYWORD_TAGS = Map.ofEntries(
        Map.entry("modi",      List.of("Modi", "BJP", "IndianPolitics")),
        Map.entry("bjp",       List.of("BJP", "IndianPolitics")),
        Map.entry("congress",  List.of("Congress", "IndianPolitics")),
        Map.entry("rahul",     List.of("RahulGandhi", "Congress", "IndianPolitics")),
        Map.entry("police",    List.of("IndianPolice", "ViralIndia")),
        Map.entry("viral",     List.of("ViralIndia", "Viral")),
        Map.entry("fight",     List.of("ViralIndia", "Shocking")),
        Map.entry("sapna",     List.of("SapnaChoudhary", "HaryanviDance")),
        Map.entry("pranjal",   List.of("PranjalDahiya", "HaryanviSong")),
        Map.entry("bhojpuri",  List.of("BhojpuriSong", "Bhojpuri")),
        Map.entry("haryanvi",  List.of("HaryanviSong", "HaryanviDance")),
        Map.entry("bollywood", List.of("Bollywood", "BollywoodSong")),
        Map.entry("dance",     List.of("DesiDance", "IndianDance")),
        Map.entry("song",      List.of("IndianSong", "Desi")),
        Map.entry("up",        List.of("UttarPradesh", "UPNews")),
        Map.entry("bihar",     List.of("Bihar", "BiharNews")),
        Map.entry("yogi",      List.of("YogiAdityanath", "UPPolitics"))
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
                List<VideoPost> posts = fetchSubredditWithRetry(subreddit);
                all.addAll(posts);
                System.out.println("  r/" + subreddit + ": " + posts.size() + " video(s)");
                Thread.sleep(10_000); // 10s between subreddits — stay under Reddit's rate limit
            } catch (Exception e) {
                System.err.println("  r/" + subreddit + ": error — " + e.getMessage());
            }
        }

        List<VideoPost> result = all.subList(0, Math.min(all.size(), limit));
        System.out.println("Found " + result.size() + " trending Reddit videos.");
        return result;
    }

    /** Retries on 429 with a 60-second back-off, up to 3 attempts. */
    private List<VideoPost> fetchSubredditWithRetry(String subreddit) throws Exception {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return fetchSubreddit(subreddit);
            } catch (RateLimitException e) {
                if (attempt == 3) throw e;
                System.out.println("  r/" + subreddit + ": 429 rate-limited — waiting 60s (attempt " + attempt + "/3)");
                Thread.sleep(60_000);
            }
        }
        return List.of();
    }

    private static class RateLimitException extends Exception {
        RateLimitException() { super("429 Too Many Requests"); }
    }

    private List<VideoPost> fetchSubreddit(String subreddit) throws Exception {
        String url = String.format(BASE_URL, subreddit);
        Request request = new Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get().build();

        try (Response response = client.newCall(request).execute()) {
            if (response.code() == 429) throw new RateLimitException();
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

                // Skip obvious non-video content: image hosts, galleries, self/text posts
                if (isNonVideo(linkedUrl, postUrl)) continue;

                // For v.redd.it: use the post permalink so yt-dlp can merge DASH audio+video.
                // For external links (YouTube, Twitter, news sites): use the link directly.
                String downloadUrl;
                if (linkedUrl != null && linkedUrl.contains("v.redd.it")) {
                    downloadUrl = postUrl;
                } else if (linkedUrl != null && !linkedUrl.contains("reddit.com")) {
                    downloadUrl = linkedUrl;
                } else {
                    downloadUrl = postUrl; // best-effort; yt-dlp will skip if no video
                }

                List<String> tags = buildTags(subreddit, title);

                // RSS is already sorted top-descending; use position as rank score
                VideoPost post = new VideoPost(
                    postId, postUrl, author, author, subreddit,
                    title, "r/" + subreddit,
                    tags, List.of(), published,
                    null, thumb,
                    entries.getLength() - i, 0, 0, 0
                );
                post.setSource("reddit");
                post.setVideoUrl(downloadUrl);
                posts.add(post);
            }
            return posts;
        }
    }

    /**
     * Builds a rich hashtag list for a Reddit post:
     * 1. Subreddit base tags (always included)
     * 2. Explicit #tags written in the post title
     * 3. Keyword-matched tags from the title (Modi, fight, dance, etc.)
     */
    private static List<String> buildTags(String subreddit, String title) {
        Set<String> tags = new LinkedHashSet<>();

        // 1. Subreddit base tags
        List<String> base = SUBREDDIT_TAGS.get(subreddit);
        if (base != null) tags.addAll(base);

        String lower = title == null ? "" : title.toLowerCase();

        // 2. Explicit #hashtags in title
        if (title != null) {
            Matcher m = HASHTAG_PATTERN.matcher(title);
            while (m.find()) tags.add(m.group(1));
        }

        // 3. Keyword-matched tags
        for (Map.Entry<String, List<String>> kv : KEYWORD_TAGS.entrySet()) {
            if (lower.contains(kv.getKey())) tags.addAll(kv.getValue());
        }

        return new ArrayList<>(tags);
    }

    private String extractLink(String html) {
        if (html == null) return null;
        Matcher m = LINK_PATTERN.matcher(html);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Returns true if the link definitely cannot be downloaded as a video.
     * Uses a whitelist: only v.redd.it, YouTube, and Reddit permalinks are kept.
     * News articles, image hosts, and unknown sites are all skipped — yt-dlp
     * cannot download them and they waste time with FAILED attempts.
     */
    private static boolean isNonVideo(String linkedUrl, String postUrl) {
        if (linkedUrl == null) return true; // no [link] means self/text post — skip
        // Always skip images and galleries
        if (linkedUrl.contains("i.redd.it")) return true;
        if (linkedUrl.matches(".*imgur\\.com/[^/]+\\.(jpg|jpeg|png|gif|webp)(\\?.*)?")) return true;
        if (linkedUrl.contains("reddit.com/gallery/")) return true;
        if (linkedUrl.equals(postUrl)) return true;
        // Whitelist: only keep links to known downloadable video sources.
        // reddit.com/r/ links are cross-posts / thread links with no downloadable video — excluded.
        boolean isVideo = linkedUrl.contains("v.redd.it")
                || linkedUrl.contains("youtube.com/watch")
                || linkedUrl.contains("youtu.be/")
                || linkedUrl.contains("youtube.com/shorts");
        return !isVideo;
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
