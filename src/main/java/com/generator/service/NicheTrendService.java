package com.generator.service;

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
import java.util.Set;

/**
 * Detects what's trending TODAY within the target niche (Indian male 18-30).
 *
 * Strategy: scan today's top posts in niche subreddits — the engagement there
 * is the real signal for what this demographic is watching right now, including
 * content that mainstream trend APIs (Google Trends) would never surface.
 *
 * Returned topics are used as search queries for Dailymotion, Bluesky, etc.
 * Combined with the evergreen base in each downloader, this ensures content
 * is both on-niche and follows today's specific artists/songs/events.
 */
public class NicheTrendService {

    private static final String RSS_URL =
        "https://www.reddit.com/r/%s/top.rss?t=day&limit=10";
    private static final String USER_AGENT =
        "desktop:com.generator.niche-trend:v1.0 (by /u/Adorable_Sky4261)";

    // Subreddits covering what Indian males actually watch: politics, shock/viral,
    // sleaze, and local controversy — not just curated dance content.
    private static final List<String> SUBREDDITS = List.of(
        // Politics & controversy — huge daily driver
        "india",
        "IndiaSpeaks",
        "unitedstatesofindia",
        // Shock & viral — accidents, fights, "unbelievable" clips
        "WTFIndia",
        "PublicFreakout",
        "dankinindia",
        // Sleaze & provocative content
        "BollywoodHot",
        "IndianActresses",
        "BollywoodMastizaade",
        // Regional/niche dance (kept but lower priority)
        "HaryanviSong",
        "BhojpuriSong"
    );

    private final OkHttpClient client;

    public NicheTrendService(OkHttpClient client) {
        this.client = client;
    }

    /**
     * Returns today's trending topics from niche subreddits — post titles
     * cleaned up and usable as search queries on other platforms.
     * Never returns null; returns empty list on total failure.
     */
    public List<String> getDailyTopics() {
        Set<String> seen  = new LinkedHashSet<>();
        List<String> topics = new ArrayList<>();

        for (String sub : SUBREDDITS) {
            try {
                List<String> titles = fetchSubredditTitles(sub);
                for (String t : titles) {
                    String cleaned = cleanTitle(t);
                    if (cleaned.length() >= 5 && seen.add(cleaned.toLowerCase())) {
                        topics.add(cleaned);
                    }
                }
                System.out.println("[NicheTrend] r/" + sub + ": " + titles.size() + " titles");
                Thread.sleep(1000);
            } catch (Exception e) {
                System.out.println("[NicheTrend] r/" + sub + " failed: " + e.getMessage());
            }
        }

        System.out.println("[NicheTrend] " + topics.size() + " daily topics detected.");
        return topics;
    }

    private List<String> fetchSubredditTitles(String sub) throws Exception {
        String url = String.format(RSS_URL, sub);
        Request req = new Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get().build();

        try (Response res = client.newCall(req).execute()) {
            if (!res.isSuccessful()) {
                System.out.println("[NicheTrend] r/" + sub + ": HTTP " + res.code() + " — skipping");
                return List.of();
            }

            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc = builder.parse(new InputSource(new StringReader(res.body().string())));

            NodeList entries = doc.getElementsByTagName("entry");
            List<String> titles = new ArrayList<>();
            for (int i = 0; i < entries.getLength(); i++) {
                Element entry = (Element) entries.item(i);
                NodeList titleNodes = entry.getElementsByTagName("title");
                if (titleNodes.getLength() > 0) {
                    String title = titleNodes.item(0).getTextContent().trim();
                    if (!title.isBlank()) titles.add(title);
                }
            }
            return titles;
        }
    }

    /**
     * Strips emojis, brackets, punctuation clutter; trims to ~70 chars.
     * Leaves the meaningful keywords that work as search queries.
     */
    private static String cleanTitle(String title) {
        // Remove emoji (Unicode ranges)
        String s = title.replaceAll("[\\p{So}\\p{Sm}\\p{Sk}\\p{Sc}\\p{Cn}]", "");
        // Remove content in square brackets: [HD], [Official], etc.
        s = s.replaceAll("\\[.*?\\]", "");
        // Remove content in parentheses: (2024), (Full Video), etc.
        s = s.replaceAll("\\(.*?\\)", "");
        // Remove pipe-separated suffixes: "Title | Channel Name"
        if (s.contains("|")) s = s.substring(0, s.indexOf('|'));
        // Remove trailing punctuation/special chars
        s = s.replaceAll("[|#@_\\-–—]+$", "").trim();
        // Collapse whitespace
        s = s.replaceAll("\\s+", " ").trim();
        // Truncate to 70 chars at a word boundary
        if (s.length() > 70) {
            s = s.substring(0, 70);
            int lastSpace = s.lastIndexOf(' ');
            if (lastSpace > 30) s = s.substring(0, lastSpace);
        }
        return s;
    }
}
