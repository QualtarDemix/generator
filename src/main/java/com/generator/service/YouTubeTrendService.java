package com.generator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import com.generator.config.WorkerConfig;
import com.google.api.client.auth.oauth2.Credential;
import com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeFlow;
import com.google.api.client.googleapis.auth.oauth2.GoogleClientSecrets;
import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.util.store.FileDataStoreFactory;
import com.google.api.services.youtube.YouTube;
import com.google.api.services.youtube.model.Video;
import com.google.api.services.youtube.model.VideoListResponse;

import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.*;

/**
 * Fetches India's top trending YouTube videos today and extracts search-friendly
 * topic strings (e.g. "Deepika Padukone", "IPL 2026 final", "Modi speech").
 * Results are merged into the Dailymotion query list alongside evergreen queries
 * and NicheTrendService (Reddit) topics.
 *
 * Uses the first available worker's stored YouTube OAuth credential — no API key needed.
 * Costs 1 YouTube Data API quota unit per call.
 */
public class YouTubeTrendService {

    // English stop-words + upload noise to strip from titles before using as queries
    private static final Set<String> STOP = Set.of(
        "a","an","the","and","or","but","in","on","at","to","for","of","with","by","from",
        "is","are","was","were","be","been","being","have","has","had","do","does","did",
        "will","would","could","should","may","might","shall","can","this","that","these",
        "those","i","you","he","she","it","we","they","me","him","her","us","them",
        // upload noise
        "full","video","hd","official","new","latest","2024","2025","2026","song","short",
        "shorts","viral","trending","funny","hot","sexy","best","top","hindi","part","ep",
        "episode","ft","feat","vs","watch","live","news","breaking","today","night","day",
        "update","highlights","trailer","teaser"
    );

    private final ObjectMapper mapper;

    public YouTubeTrendService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * Returns up to 15 topic strings extracted from India's trending YouTube videos.
     * Never throws — returns empty list on any error.
     */
    public List<String> getDailyTopics() {
        try {
            YouTube yt = buildClient();
            if (yt == null) {
                System.out.println("[YTTrend] No YouTube credential available — skipping.");
                return List.of();
            }

            VideoListResponse resp = yt.videos()
                .list(List.of("snippet"))
                .setChart("mostPopular")
                .setRegionCode("IN")
                .setMaxResults(25L)
                .execute();

            if (resp.getItems() == null || resp.getItems().isEmpty()) return List.of();

            List<String> topics = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();

            for (Video v : resp.getItems()) {
                String title = v.getSnippet() != null ? v.getSnippet().getTitle() : "";
                // Try extracting a clean multi-word phrase from the title
                String topic = extractTopic(title);
                if (topic != null && seen.add(topic.toLowerCase())) {
                    topics.add(topic);
                }
                // Also grab tags if present
                List<String> tags = v.getSnippet().getTags();
                if (tags != null) {
                    for (String tag : tags) {
                        String cleaned = tag.trim();
                        if (cleaned.length() >= 3 && cleaned.length() <= 40
                                && seen.add(cleaned.toLowerCase())) {
                            topics.add(cleaned);
                            if (topics.size() >= 15) break;
                        }
                    }
                }
                if (topics.size() >= 15) break;
            }

            System.out.println("[YTTrend] " + topics.size() + " topics from YouTube India trending: "
                + topics.stream().limit(5).toList() + (topics.size() > 5 ? "..." : ""));
            return topics;

        } catch (Exception e) {
            System.out.println("[YTTrend] Failed: " + e.getMessage());
            return List.of();
        }
    }

    /**
     * Extracts the most meaningful 2-4 word phrase from a video title.
     * Strips noise words and upload clutter. Returns null if nothing useful remains.
     */
    private static String extractTopic(String title) {
        if (title == null || title.isBlank()) return null;

        // Remove content in brackets/parens
        String s = title.replaceAll("\\[.*?\\]", "").replaceAll("\\(.*?\\)", "");
        // Remove pipe separators and everything after
        if (s.contains("|")) s = s.substring(0, s.indexOf('|'));
        // Remove non-alphanumeric except spaces and hyphens
        s = s.replaceAll("[^\\p{L}\\p{N} \\-]", " ").trim();
        // Collapse whitespace
        s = s.replaceAll("\\s+", " ").trim();

        // Split and filter stop-words — keep meaningful tokens
        String[] words = s.split(" ");
        List<String> kept = new ArrayList<>();
        for (String w : words) {
            String lower = w.toLowerCase();
            if (w.length() >= 3 && !STOP.contains(lower)) kept.add(w);
        }

        if (kept.isEmpty()) return null;
        // Return first 4 meaningful words as a search phrase
        String phrase = String.join(" ", kept.subList(0, Math.min(4, kept.size())));
        return phrase.length() >= 5 ? phrase : null;
    }

    /** Tries each YouTube-configured worker until one with a stored credential is found. */
    private YouTube buildClient() {
        try {
            WorkerConfig[] workers = mapper.readValue(
                new java.io.File(AppConfig.WORKERS_CONFIG), WorkerConfig[].class);
            for (WorkerConfig w : workers) {
                if (w.youtube() == null || !w.youtube().isConfigured()) continue;
                try {
                    YouTube yt = buildYouTubeClient(w.youtube().tokenDir(), w.youtube().resolvedSecretsFile());
                    System.out.println("[YTTrend] Using credential from worker: " + w.id());
                    return yt;
                } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            System.out.println("[YTTrend] Could not read workers.json: " + e.getMessage());
        }
        return null;
    }

    private static YouTube buildYouTubeClient(String tokenDir, String secretsFile) throws Exception {
        var jf = GsonFactory.getDefaultInstance();
        var tr = GoogleNetHttpTransport.newTrustedTransport();
        GoogleClientSecrets secrets = GoogleClientSecrets.load(jf,
            new InputStreamReader(new FileInputStream(secretsFile)));
        GoogleAuthorizationCodeFlow flow = new GoogleAuthorizationCodeFlow.Builder(
            tr, jf, secrets, List.of("https://www.googleapis.com/auth/youtube"))
            .setDataStoreFactory(new FileDataStoreFactory(new java.io.File(tokenDir)))
            .setAccessType("offline").build();
        Credential cred = flow.loadCredential("user");
        if (cred == null) throw new RuntimeException("No stored credential in " + tokenDir);
        return new YouTube.Builder(tr, jf, cred).setApplicationName("generator").build();
    }
}
