package com.generator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

public class TrendingHashtagService {

    private static final String TRENDS_URL =
        "https://trends.google.com/trends/api/dailytrends?hl=en-IN&tz=-330&geo=IN&ns=15";

    private static final List<String> FALLBACK_TAGS = List.of(
        "#india #viral #trending #funny #cricket #shorts",
        "#india #bollywood #viral #trending #facts #fyp",
        "#cricket #india #viral #trending #funny #shorts",
        "#india #desi #viral #funny #trending #fyp",
        "#india #facts #mindblown #viral #trending #shorts"
    );

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public TrendingHashtagService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    public String getTrendingHashtags() {
        try {
            List<String> trending = fetchTrendingTopics();
            if (trending.isEmpty()) return fallback();

            List<String> trendTags = new ArrayList<>();
            for (String topic : trending) {
                String tag = "#" + topic.replaceAll("[^a-zA-Z0-9]", "").toLowerCase();
                if (tag.length() > 2 && tag.length() < 30) trendTags.add(tag);
                if (trendTags.size() == 3) break;
            }

            String[] evergreenOptions = {
                "#facts #didyouknow #mindblown #knowledge",
                "#amazingfacts #learneveryday #curious #science",
                "#interestingfacts #mindblowing #psychology #fyp",
                "#factsdaily #viral #knowledge #learnmore"
            };
            String evergreen = evergreenOptions[new Random().nextInt(evergreenOptions.length)];

            return String.join(" ", trendTags) + " " + evergreen;

        } catch (Exception e) {
            System.out.println("Trending fetch failed, using fallback tags: " + e.getMessage());
            return fallback();
        }
    }

    /**
     * Returns today's trending search topics from Google Trends India.
     * Used by content discovery to dynamically drive download queries.
     * Falls back to an empty list (callers should add their own evergreen base).
     */
    public List<String> getDailyTopics() {
        try {
            return fetchTrendingTopics();
        } catch (Exception e) {
            System.out.println("[Trends] Could not fetch daily topics: " + e.getMessage());
            return List.of();
        }
    }

    private List<String> fetchTrendingTopics() throws Exception {
        Request req = new Request.Builder()
            .url(TRENDS_URL)
            .addHeader("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
            .build();

        try (Response r = client.newCall(req).execute()) {
            String raw = r.body().string();

            int jsonStart = raw.indexOf('{');
            if (jsonStart == -1) throw new RuntimeException("Unexpected response format");
            raw = raw.substring(jsonStart);

            JsonNode root = mapper.readTree(raw);
            JsonNode stories = root.path("default").path("trendingSearchesDays");
            if (stories.isMissingNode() || stories.isEmpty()) return List.of();

            List<String> topics = new ArrayList<>();
            JsonNode searches = stories.get(0).path("trendingSearches");
            for (JsonNode search : searches) {
                String title = search.path("title").path("query").asText();
                if (!title.isBlank()) topics.add(title);
                if (topics.size() == 10) break;
            }
            return topics;
        }
    }

    private String fallback() {
        return FALLBACK_TAGS.get(new Random().nextInt(FALLBACK_TAGS.size()));
    }
}
