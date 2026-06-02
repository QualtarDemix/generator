package com.generator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import okhttp3.*;

import java.util.List;
import java.util.Random;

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

    private static final String[][] DESCRIPTION_STYLES = {
        // {style instruction, hashtag placement}
        {"Write 2-3 short punchy sentences. React first, explain second.", "end"},
        {"Open with a rhetorical question, then give your take in 1-2 sentences.", "end"},
        {"Write it like a voice note transcript — run-on, casual, real.", "inline"},
        {"One-liner reaction followed by one sentence of context. Keep it under 60 words.", "end"},
        {"Start mid-thought as if continuing a conversation. Use 'so' or 'anyway' or 'ok but'.", "inline"},
        {"Write exactly 3 sentences: shock → detail → personal opinion.", "end"},
        {"Use all lowercase. Short fragments. Stream of consciousness.", "end"},
        {"React like you just showed this to someone in person. Max 2 sentences.", "inline"},
        {"Ask a genuine question at the end after your 1-2 sentence reaction.", "end"},
        {"Write like a reddit comment — a bit dry, slightly sarcastic, self-aware.", "end"},
    };

    private HumanizedMeta callGroq(String title, String desc,
                                    List<String> tags, String trendingHashtags) throws Exception {
        String tagHint = tags.isEmpty() ? "none" : String.join(", ", tags);

        String[] style = DESCRIPTION_STYLES[new Random().nextInt(DESCRIPTION_STYLES.length)];
        String styleInstruction = style[0];
        String hashtagPlacement = style[1];
        String hashtagNote = hashtagPlacement.equals("inline")
            ? "Weave 2-3 of the most relevant hashtags naturally at the end of sentences or after key words inside the description text itself. Put the rest in the hashtags field."
            : "Keep all hashtags out of the description — put them in the hashtags field only.";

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

            Rules for the description — use THIS specific style for this video:
            %s
            - DO NOT say "check this out" or "follow for more"
            - %s

            Rules for hashtags (pick 5-8 relevant ones, as a single space-separated string with # prefix):
            - Mix 2-3 from original tags (if relevant)
            - Mix 2-3 from trending
            - Add 1-2 generic engagement tags like #fyp #viral #trending

            Respond ONLY in this exact JSON, nothing else:
            {"title": "...", "description": "...", "hashtags": "..."}
            """.formatted(title, desc != null ? desc : title, tagHint, trendingHashtags,
                          styleInstruction, hashtagNote);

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
