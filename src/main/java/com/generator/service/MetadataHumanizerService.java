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

    // Small tweaks to apply to the description — rotate through these
    private static final String[] DESC_TWEAKS = {
        "Add one short punchy sentence at the end that makes people want to comment.",
        "Add one rhetorical question at the end that sparks debate.",
        "Add one sentence at the start that hooks the reader before the original text.",
        "Make the first sentence slightly more dramatic without changing the facts.",
        "End with a one-word or two-word kicker on its own line (e.g. 'insane.' or 'no words.').",
        "Add a relatable reaction line at the end, like something you'd say out loud watching this.",
    };

    private HumanizedMeta callGroq(String title, String desc,
                                    List<String> tags, String trendingHashtags) throws Exception {
        String tagHint = tags.isEmpty() ? "none" : String.join(", ", tags);
        String tweak = DESC_TWEAKS[new Random().nextInt(DESC_TWEAKS.length)];

        String prompt = """
            This video went viral. Your job is LIGHT EDITING only — preserve the original voice, language, and meaning. Do NOT rewrite from scratch.

            Original title: %s
            Original description: %s
            Original hashtags: %s
            Trending hashtags to consider adding: %s

            Instructions:

            Title — tweak only if needed (max 80 chars):
            - Keep it close to the original. Only change if it has obvious spam words or is too long.
            - Do not add corporate or clickbait phrases.

            Description — KEEP the original text mostly intact:
            - Preserve the original wording, tone, and language.
            - One small change only: %s
            - Do NOT rewrite the whole thing. Max 20%% changed.
            - Do not add "check this out", "follow for more", or any call to action.

            Hashtags — keep original tags, add 2-3 from trending if relevant (space-separated with # prefix, 6-10 total):
            - Always keep the original hashtags.
            - Only add trending ones that genuinely fit the content.

            Respond ONLY in this exact JSON, nothing else:
            {"title": "...", "description": "...", "hashtags": "..."}
            """.formatted(title, desc != null ? desc : title, tagHint, trendingHashtags, tweak);

        String body = mapper.writeValueAsString(mapper.createObjectNode()
            .put("model", AppConfig.GROQ_MODEL)
            .put("temperature", 0.5)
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
