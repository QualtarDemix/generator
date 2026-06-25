package com.generator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import okhttp3.*;

import java.util.List;

/**
 * Rewrites video metadata before upload using Groq AI.
 *
 * Phase 4 — Conversion-First prompt:
 *   Previous prompt was defensive ("avoid duplicate detection"). This is offensive:
 *   every title now has a curiosity gap hook, emotional trigger in the first 5 words,
 *   and a direct CTA. Description is niche-aware and short. Hashtags are curated.
 *   A pinned-comment script is generated to spike early engagement signals.
 *
 * Falls back to original metadata if Groq fails or returns unparseable JSON.
 */
public class MetadataHumanizerService {

    public record HumanizedMeta(String title, String description, String hashtags, String pinnedComment) {}

    private final OkHttpClient client;
    private final ObjectMapper mapper;

    public MetadataHumanizerService(OkHttpClient client, ObjectMapper mapper) {
        this.client = client;
        this.mapper = mapper;
    }

    /**
     * @param niche      worker's assigned niche (e.g. "cricket", "bhojpuri", "comedy") — used for niche CTA
     * @param isFallback true when the video was claimed via fallback (niche pool dry) — uses generic CTA
     *                   to avoid misleading subscribers about what the channel posts
     */
    public HumanizedMeta humanize(String originalTitle, String originalDesc,
                                   List<String> originalTags, String trendingHashtags,
                                   String niche, boolean isFallback) {
        String rawTitle = (originalTitle != null && !originalTitle.isBlank()) ? originalTitle : "video";
        String rawDesc  = (originalDesc  != null && !originalDesc.isBlank())  ? originalDesc  : rawTitle;
        String rawTags  = originalTags.isEmpty() ? "" : String.join(", ", originalTags);

        try {
            HumanizedMeta result = callGroq(rawTitle, rawDesc, rawTags, trendingHashtags, niche, isFallback);
            System.out.println("[Humanizer] Title: " + result.title() + (isFallback ? " [fallback-generic-CTA]" : ""));
            return result;
        } catch (Exception e) {
            System.out.println("[Humanizer] Groq failed (" + e.getMessage() + ") — using original metadata");
            return fallback(rawTitle, rawDesc, originalTags, trendingHashtags);
        }
    }

    // ── Groq call ─────────────────────────────────────────────────────────────

    private HumanizedMeta callGroq(String title, String desc, String tags, String trendingHashtags,
                                    String niche, boolean isFallback) throws Exception {
        String ctaInstruction = isFallback
            ? """
   - End with a generic CTA: "🔥 Subscribe for more viral Indian videos!"
   - Examples: "You won't believe this 🔥 Subscribe for more viral Indian videos!"
               "This is insane 😂 Subscribe for more viral Indian videos!"
"""
            : """
   - End with a niche CTA: "🔥 Subscribe for daily [niche] shorts!" where [niche] = %s
   - Examples of the pattern:
       "You won't believe this catch 🏏 Subscribe for daily cricket shorts!"
       "This bhojpuri stage went crazy 🔥 Subscribe for daily bhojpuri shorts!"
       "Watch till the end — insane 😂 Subscribe for daily comedy shorts!"
""".formatted(niche != null && !niche.isBlank() ? niche : "viral");

        String descInstruction = isFallback
            ? "   - Last sentence: \"Follow for more viral Indian content! 🔥\""
            : "   - Last sentence: \"Follow for more daily %s shorts! 🔥\"".formatted(
                niche != null && !niche.isBlank() ? niche : "viral");

        String prompt = """
You are a viral Shorts copywriter specialising in Indian content for YouTube, Instagram, and Facebook.
You will be given the original metadata of a short video and must rewrite it to maximise subscriber conversion.

ORIGINAL METADATA:
Title: %s
Description: %s
Tags: %s
Trending hashtags today: %s

YOUR TASK:

1. TITLE (max 90 characters, no emojis inside the title text itself):
   - First 5 words MUST contain an emotional trigger (shock, curiosity, pride, or laughter).
   - Create a curiosity gap — hint at the outcome but don't fully reveal it.
%s
2. DESCRIPTION (2–3 sentences, conversational, ends with "Follow for more!"):
   - Tease what happens without spoiling it.
%s

3. HASHTAGS (exactly 15 hashtags as a single space-separated string starting with #):
   - Mix: 5 niche-specific, 5 broad Indian viral, 5 from trending hashtags provided.
   - No duplicates.

4. PINNED_COMMENT (one punchy question to spark comments, max 120 characters):
   - Must be divisive or opinion-baiting so people feel compelled to reply.
   - Examples: "Out or not out? Drop your verdict below! 👇"
               "Who sang this better — old version or new? Comment NOW 👇"
               "Tag someone who dances exactly like this 😂👇"

Respond ONLY in this exact JSON format, no markdown, no extra text:
{"title":"...","description":"...","hashtags":"...","pinnedComment":"..."}
""".formatted(title, desc.length() > 300 ? desc.substring(0, 300) : desc, tags,
              trendingHashtags != null ? trendingHashtags : "", ctaInstruction, descInstruction);

        String requestBody = mapper.writeValueAsString(mapper.createObjectNode()
            .put("model", AppConfig.GROQ_MODEL)
            .put("temperature", 0.85)
            .put("max_tokens", 600)
            .set("messages", mapper.createArrayNode()
                .add(mapper.createObjectNode()
                    .put("role", "user")
                    .put("content", prompt))));

        Request request = new Request.Builder()
            .url(AppConfig.GROQ_API_URL)
            .header("Authorization", "Bearer " + AppConfig.GROQ_API_KEY)
            .header("Content-Type", "application/json")
            .post(RequestBody.create(requestBody, MediaType.get("application/json")))
            .build();

        try (Response response = client.newCall(request).execute()) {
            String body = response.body().string();
            if (!response.isSuccessful()) throw new Exception("HTTP " + response.code() + ": " + body);

            String raw = mapper.readTree(body).at("/choices/0/message/content").asText("").trim();
            raw = raw.replace("```json", "").replace("```", "").trim();

            JsonNode parsed = mapper.readTree(raw);
            String newTitle   = sanitizeTitle(parsed.path("title").asText("").trim());
            String newDesc    = parsed.path("description").asText("").trim();
            String newTags    = parsed.path("hashtags").asText("").trim();
            String pinnedCmt  = parsed.path("pinnedComment").asText("").trim();

            if (newTitle.isEmpty()) throw new Exception("Groq returned empty title");

            return new HumanizedMeta(newTitle, newDesc.isEmpty() ? title : newDesc,
                                     newTags.isEmpty() ? buildFallbackHashtags(trendingHashtags) : newTags,
                                     pinnedCmt);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Truncate to 100 chars (YouTube hard limit). */
    private static String sanitizeTitle(String t) {
        return t.length() > 100 ? t.substring(0, 97) + "..." : t;
    }

    private static String buildFallbackHashtags(String trending) {
        String base = "#Shorts #ViralVideo #IndianViral #Trending #Reels";
        return (trending != null && !trending.isBlank()) ? base + " " + trending : base;
    }

    private HumanizedMeta fallback(String title, String desc, List<String> tags, String trending) {
        String t = sanitizeTitle(title);
        String h = tags.isEmpty() ? buildFallbackHashtags(trending) : "#" + String.join(" #", tags);
        return new HumanizedMeta(t, desc, h, "");
    }
}
