package com.generator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import okhttp3.*;

import java.util.List;

public class MetadataHumanizerService {

    public record HumanizedMeta(String title, String description, String hashtags) {}

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public MetadataHumanizerService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    public HumanizedMeta humanize(String originalTitle, String originalDesc,
                                   List<String> originalTags, String trendingHashtags) {
        try {
            return callGroq(originalTitle, originalDesc, originalTags, trendingHashtags);
        } catch (Exception e) {
            System.out.println("  Humanizer failed (" + e.getMessage() + "), using original metadata.");
            return fallback(originalTitle, originalDesc, originalTags, trendingHashtags);
        }
    }

    private HumanizedMeta callGroq(String title, String desc,
                                    List<String> tags, String trendingHashtags) throws Exception {
        String tagHint = tags.isEmpty() ? "none" : String.join(", ", tags);

        String prompt = """
            Rewrite this video's title, caption, and hashtags so it sounds like a REAL PERSON casually sharing a video they found — not a brand, bot, or marketer.

            Original title: %s
            Original description: %s
            Original tags: %s
            Trending hashtags to consider: %s

            Rules for the title (max 80 chars):
            - Punchy, curiosity-driven, like something you'd text a friend
            - No corporate phrases ("check out", "amazing", "incredible journey", etc.)
            - Can start with a lowercase word for authenticity
            - Occasional rhetorical question works well

            Rules for the description (2-4 sentences):
            - Sounds like a real person explaining why they're sharing it
            - Use casual language, personal reaction words (omg, bro, wait, ngl, literally, ok but)
            - One personal observation about the content
            - DO NOT say "check this out" or "follow for more"

            Rules for hashtags (pick 5-8 relevant ones, as a single space-separated string with # prefix):
            - Mix 2-3 from original tags (if relevant)
            - Mix 2-3 from trending
            - Add 1-2 generic engagement tags like #fyp #viral #trending

            Respond ONLY in this exact JSON, nothing else:
            {"title": "...", "description": "...", "hashtags": "..."}
            """.formatted(title, desc != null ? desc : title, tagHint, trendingHashtags);

        String body = mapper.writeValueAsString(mapper.createObjectNode()
            .put("model", AppConfig.GROQ_MODEL)
            .put("temperature", 0.85)
            .put("max_tokens", 400)
            .set("messages", mapper.createArrayNode()
                .add(mapper.createObjectNode()
                    .put("role", "user")
                    .put("content", prompt))));

        Request request = new Request.Builder()
            .url(AppConfig.GROQ_API_URL)
            .header("Authorization", "Bearer " + AppConfig.GROQ_API_KEY)
            .header("Content-Type", "application/json")
            .post(RequestBody.create(body, MediaType.get("application/json")))
            .build();

        try (Response response = client.newCall(request).execute()) {
            String raw = response.body().string();
            String content = mapper.readTree(raw).at("/choices/0/message/content").asText().trim();

            if (content.startsWith("```")) {
                content = content.replaceAll("```[a-z]*\\n?", "").replaceAll("```", "").trim();
            }

            JsonNode result = mapper.readTree(content);
            return new HumanizedMeta(
                result.path("title").asText(title),
                result.path("description").asText(desc),
                result.path("hashtags").asText(trendingHashtags)
            );
        }
    }

    private HumanizedMeta fallback(String title, String desc, List<String> tags, String trending) {
        String hashtags = tags.isEmpty()
                ? trending
                : "#" + String.join(" #", tags.subList(0, Math.min(tags.size(), 4))) + " " + trending;
        return new HumanizedMeta(title, desc != null ? desc : title, hashtags);
    }
}
