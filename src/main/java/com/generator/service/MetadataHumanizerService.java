package com.generator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.generator.config.AppConfig;
import okhttp3.*;

import java.util.List;

/**
 * Rewrites video metadata before upload using Groq AI.
 *
 * Phase 5 — Subscriber-First title framing (per-worker niche persona):
 *   Each worker gets a dedicated system persona and title formula tuned to maximise
 *   subscriber conversion rather than just views:
 *
 *   cricket  (worker1 — Media Neutek):
 *     Debate-bait / hot-take format. Every title makes a viewer either strongly agree
 *     or strongly disagree → both reactions drive a subscribe.
 *     Formula: "[Bold claim | Cricket keyword]" or "Why [Player/Team] [Did X] | [Context]"
 *
 *   bhojpuri (worker2 — Lazy Ninja):
 *     Hindi/Hinglish cultural framing targeting UP/Bihar/MP viewers.
 *     Hooks: sasural humor, village nostalgia, Bhojpuri celebrity name-drops.
 *     Formula: "[Relatable Hindi emotion] | Bhojpuri Viral"
 *
 *   cursed   (worker3 — Percolator):
 *     "Real incident" + hyperlocal location/year + cliffhanger cut-off.
 *     This format has the highest subscriber conversion of the three — viewers must
 *     subscribe to find out what happened next.
 *     Formula: "[Location] में [Year] में जो हुआ वो आज तक... | असली घटना"
 *
 *   All Hindi text uses explicit UTF-8 encoding on both the request and response to
 *   prevent mojibake when the Groq API response Content-Type omits a charset declaration.
 *
 *   Falls back to original metadata if Groq fails or returns unparseable JSON.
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
     * @param niche      worker's assigned niche ("cricket", "bhojpuri", "cursed") — drives title formula
     * @param isFallback true when the video was claimed via fallback (niche pool dry) — uses generic CTA
     */
    public HumanizedMeta humanize(String originalTitle, String originalDesc,
                                   List<String> originalTags, String trendingHashtags,
                                   String niche, boolean isFallback) {
        return humanize(originalTitle, originalDesc, originalTags, trendingHashtags, niche, isFallback, java.util.Set.of());
    }

    /**
     * @param usedTitles titles already used on this platform — Groq is instructed to avoid them
     */
    public HumanizedMeta humanize(String originalTitle, String originalDesc,
                                   List<String> originalTags, String trendingHashtags,
                                   String niche, boolean isFallback,
                                   java.util.Set<String> usedTitles) {
        // If original title is garbage, replace with niche hint so Groq has something to work with
        String rawTitle = (originalTitle != null && !originalTitle.isBlank() && !isGarbageTitle(originalTitle))
                ? originalTitle : (niche != null ? niche + " viral video" : "viral video");
        String rawDesc  = (originalDesc  != null && !originalDesc.isBlank())  ? originalDesc  : rawTitle;

        try {
            HumanizedMeta result = callGroq(rawTitle, rawDesc, trendingHashtags, niche, isFallback, usedTitles, 0.85);
            // If Groq still returns garbage, retry once at higher temperature
            if (isGarbageTitle(result.title())) {
                System.out.println("[Humanizer] Garbage title returned — retrying: '" + result.title() + "'");
                result = callGroq(rawTitle, rawDesc, trendingHashtags, niche, isFallback, usedTitles, 1.0);
            }
            System.out.println("[Humanizer] Title: " + result.title());
            return result;
        } catch (Exception e) {
            System.out.println("[Humanizer] Groq failed (" + e.getMessage() + ") — using original metadata");
            return fallback(rawTitle, rawDesc, originalTags, trendingHashtags);
        }
    }

    // ── Groq call ─────────────────────────────────────────────────────────────

    private HumanizedMeta callGroq(String title, String desc, String trendingHashtags,
                                    String niche, boolean isFallback,
                                    java.util.Set<String> usedTitles, double temperature) throws Exception {
        String nicheLabel    = (niche != null && !niche.isBlank()) ? niche : "indian viral";
        String systemPrompt  = buildSystemPrompt(nicheLabel, isFallback);
        String userPrompt    = buildUserPrompt(title, desc, trendingHashtags, nicheLabel, isFallback, usedTitles);

        String requestBody = mapper.writeValueAsString(mapper.createObjectNode()
            .put("model", AppConfig.GROQ_MODEL)
            .put("temperature", temperature)
            .put("max_tokens", 800)
            .set("messages", mapper.createArrayNode()
                .add(mapper.createObjectNode()
                    .put("role", "system")
                    .put("content", systemPrompt))
                .add(mapper.createObjectNode()
                    .put("role", "user")
                    .put("content", userPrompt))));

        // Explicit UTF-8 encoding on the outbound request so Hindi characters in the
        // system/user prompts are not mangled by the default platform encoding.
        byte[] requestBytes = requestBody.getBytes(java.nio.charset.StandardCharsets.UTF_8);

        Request request = new Request.Builder()
            .url(AppConfig.GROQ_API_URL)
            .header("Authorization", "Bearer " + AppConfig.GROQ_API_KEY)
            .header("Content-Type", "application/json; charset=utf-8")
            .post(RequestBody.create(requestBytes, MediaType.get("application/json; charset=utf-8")))
            .build();

        try (Response response = client.newCall(request).execute()) {
            // Explicit UTF-8 decode on the response — prevents mojibake when Content-Type
            // header omits a charset declaration (common with JSON APIs).
            String body = new String(response.body().bytes(), java.nio.charset.StandardCharsets.UTF_8);
            if (!response.isSuccessful()) throw new Exception("HTTP " + response.code() + ": " + body);

            String raw = mapper.readTree(body).at("/choices/0/message/content").asText("").trim();
            raw = raw.replace("```json", "").replace("```", "").trim();

            JsonNode parsed  = mapper.readTree(raw);
            String newTitle  = parsed.path("title").asText("").trim();
            String newDesc   = parsed.path("description").asText("").trim();
            String newTags   = parsed.path("hashtags").asText("").trim();
            String pinnedCmt = parsed.path("pinnedComment").asText("").trim();

            String finalTitle = sanitizeTitle(newTitle.isEmpty() ? title : newTitle);
            String finalTags  = newTags.isEmpty() ? buildFallbackHashtags(trendingHashtags) : newTags;

            return new HumanizedMeta(finalTitle, newDesc.isEmpty() ? title : newDesc, finalTags, pinnedCmt);
        }
    }

    // ── Niche-specific prompt builders ────────────────────────────────────────

    private static String buildSystemPrompt(String niche, boolean isFallback) {
        if (isFallback) {
            return "You are a viral Indian content copywriter for YouTube Shorts. "
                 + "Write titles that appeal to a broad Indian audience aged 18-35 with strong emotional hooks and curiosity gaps.";
        }
        return switch (niche.toLowerCase()) {
            case "cricket" -> """
You are a YouTube Shorts copywriter for a cricket debate/hot-takes channel (Media Neutek) targeting Indian cricket fans aged 18-35.
Your specialty is debate-bait titles: every title must make a viewer either strongly agree or strongly disagree — both reactions drive a subscribe.
Your persona: bold, opinionated cricket analyst who says what nobody else will.
Every title must feel like a conversation-starter that fans will want to share and argue about.""";

            case "bhojpuri" -> """
You are a YouTube Shorts copywriter for a Bhojpuri viral content channel (Lazy Ninja) targeting viewers from UP, Bihar, and MP aged 18-45.
Your audience responds to: sasural (ससुराल) humor, village nostalgia (गाँव की याद), Bhojpuri celebrity name-drops (Khesari Lal Yadav, Pawan Singh, Shilpi Raj, Neelkamal Singh), desh-bhakti, weddings, and festivals.
Write titles in Hindi/Hinglish that feel authentic and emotionally resonant to the Bhojpuri community.
Unicode Hindi text is fully supported — write in Devanagari script directly, do NOT transliterate Hindi into Roman letters unless mixing for stylistic effect.""";

            case "cursed" -> """
You are a YouTube Shorts copywriter for a Hindi paranormal/horror channel covering real incidents, haunted locations, and cursed events in India (Percolator channel).
Your job: reframe EVERY clip as a real documented paranormal incident from India.
Your titles must always contain: (1) a specific-sounding location (state/village) or year, (2) a cliffhanger that cuts off before the reveal, (3) a "real incident" signal in Hindi.
Goal: maximum subscriber conversion — the viewer must feel compelled to follow this channel to find out what happened next.
Unicode Hindi text is fully supported — write titles in Devanagari script with some English keywords for YouTube search.""";

            default -> "You are a viral Indian content copywriter for YouTube Shorts. "
                     + "Write titles that appeal to a broad Indian audience aged 18-35.";
        };
    }

    private static String buildUserPrompt(String title, String desc, String trendingHashtags,
                                           String niche, boolean isFallback,
                                           java.util.Set<String> usedTitles) {
        String safeDesc = desc.length() > 300 ? desc.substring(0, 300) : desc;
        String avoidBlock = usedTitles.isEmpty() ? "" :
            "\nTITLES ALREADY USED — DO NOT REPEAT OR CLOSELY PARAPHRASE ANY OF THESE:\n"
            + usedTitles.stream().limit(10).map(t -> "- " + t).collect(java.util.stream.Collectors.joining("\n"))
            + "\nUse a completely different location, player, year, or angle.\n";
        return """
ORIGINAL CLIP METADATA:
Title: %s
Description: %s
Niche: %s
Trending hashtags today: %s
%s
Respond ONLY in this exact JSON format, no markdown, no extra text:
{"title":"...","description":"...","hashtags":"...","pinnedComment":"..."}

TITLE RULES (max 65 characters):
%s

DESCRIPTION RULES (2–3 sentences, conversational):
- Tease what happens without spoiling it.
%s

HASHTAGS (exactly 15 hashtags, single space-separated string starting with #):
- Mix: 5 niche-specific (%s), 5 broad Indian viral (#IndianViral #Desi #Trending #Shorts #Reels), 5 from today's trending hashtags.
- No duplicates. No spaces inside a hashtag.

PINNED COMMENT:
%s
""".formatted(
            title, safeDesc, niche,
            trendingHashtags != null ? trendingHashtags : "",
            avoidBlock,
            buildTitleInstruction(niche, isFallback),
            buildDescCta(niche, isFallback),
            buildHashtagSeeds(niche),
            buildPinnedInstruction(niche, isFallback)
        );
    }

    private static String buildTitleInstruction(String niche, boolean isFallback) {
        if (isFallback) {
            return """
- First 3-5 words must be an emotional trigger (curiosity, shock, joy).
- Include 1-2 high-search-volume keywords for Indian viral content.
- Do NOT add hashtags in the title.""";
        }
        return switch (niche.toLowerCase()) {
            case "cricket" -> """
- Must be a hot take, controversial opinion, or surprising tactical observation about the clip.
- Choose one formula:
  Formula A: "[Bold claim about player or team] | [Cricket keyword]"
    e.g. "Kohli Proved Everyone Wrong | IPL 2024", "India's Worst Decision Ever | Real Reason"
  Formula B: "Why [Player/Team] [Did/Lost/Won] | [What It Means]"
    e.g. "Why Bumrah is Unstoppable | Cricket Science", "Why India REALLY Lost That Match"
- English preferred; Hinglish acceptable for emotional punch.
- Do NOT open with a generic word like "Unbelievable" or "Incredible" alone — be specific about player or moment.
- Do NOT add hashtags in the title.""";

            case "bhojpuri" -> """
- Write in Hindi/Hinglish. Must feel authentic to Bhojpuri-speaking viewers from UP/Bihar/MP.
- Include at least one cultural hook: sasural (ससुराल), gaon (गाँव), Bhojpuri celebrity, festival, or village emotion.
- If relevant to the clip, namedrop Khesari Lal Yadav, Pawan Singh, Shilpi Raj, or Sapna Choudhary — these names drive search traffic.
- Always include "Bhojpuri" or "भोजपुरी" in the title to lock niche identity.
- Formula: "[Relatable Hindi emotion or situation] | Bhojpuri Viral"
  e.g. "भइया इ देखो... ससुराल वाला भी हँस पड़ा | Bhojpuri Viral"
       "खेसारी भाई देखते रह गए | Bhojpuri Dance Viral"
       "गाँव की याद आ गई इस video देखकर | भोजपुरी"
- Write Devanagari characters directly — do NOT transliterate to Roman.
- Do NOT add hashtags in the title.""";

            case "cursed" -> """
- REQUIRED: include a cliffhanger — the title cuts off before revealing the outcome.
- REQUIRED: include a location (state/city/village name) OR a year to signal authenticity.
- REQUIRED: include "असली घटना", "सच्ची कहानी", or "Real Incident" in the title.
- Choose one formula:
  Formula A: "[Location] में [Year] में जो हुआ वो आज तक... | असली घटना"
    e.g. "UP के इस गाँव में 2019 में जो हुआ वो आज तक कोई नहीं भूला | असली घटना"
  Formula B: "[Time detail] इस जगह पर [what started happening]... | Real Horror"
    e.g. "रात 2 बजे इस हवेली में जो दिखा वो कैमरे ने कैद कर लिया... | Real Horror"
  Formula C: "[Number] लोगों ने [what they saw]... आगे क्या हुआ?"
    e.g. "3 लोगों ने इस सड़क पर जो देखा वो बताने से डर रहे हैं..."
- Write Devanagari characters directly. Include 1-2 English words for YouTube search reach.
- Do NOT add hashtags in the title.""";

            default -> """
- First 3-5 words must be an emotional trigger (curiosity, shock, fear, joy).
- Include 1-2 high-search-volume keywords.
- Do NOT add hashtags in the title.""";
        };
    }

    private static String buildDescCta(String niche, boolean isFallback) {
        if (isFallback) return "   - Last sentence: \"Follow for more viral Indian content! 🔥\"";
        return switch (niche.toLowerCase()) {
            case "cricket"  -> "   - Last sentence: \"Follow for daily cricket hot takes — new opinion every day! ⚡\"";
            case "bhojpuri" -> "   - Last sentence in Hindi: \"रोज नई Bhojpuri viral video के लिए follow करो! 🔥\"";
            case "cursed"   -> "   - Last sentence must be eerie and leave the viewer unsettled: \"Subscribe — there are stories from this place that are far darker than this one.\"";
            default         -> "   - Last sentence: \"Follow for more viral Indian content! 🔥\"";
        };
    }

    private static String buildHashtagSeeds(String niche) {
        return switch (niche != null ? niche.toLowerCase() : "") {
            case "cricket"  -> "#CricketShorts #IPL #IndianCricket #CricketFans #BCCI";
            case "bhojpuri" -> "#BhojpuriSong #BhojpuriViral #Bhojpuri #BhojpuriDance #DehatiBhojpuri";
            case "cursed"   -> "#HauntedIndia #GhostStory #ParanormalIndia #CursedPlace #IndiaHorror";
            default         -> "#IndianViral #DesiContent #Shorts #ViralIndia #Trending";
        };
    }

    private static String buildPinnedInstruction(String niche, boolean isFallback) {
        if (isFallback) {
            return "- One punchy engagement question, max 120 characters. Example: \"Tag someone who needs to see this 👇\"";
        }
        return switch (niche.toLowerCase()) {
            case "cricket" -> """
- One cricket opinion poll, max 120 characters. Must make fans pick a side.
- Examples:
  "Do you agree? Drop YES or NO below 👇"
  "Was this the right call? Tell me in the comments 👇"
  "Hot take — was [player] right or wrong here? 🏏👇" """;

            case "bhojpuri" -> """
- One question in Hindi that makes Bhojpuri viewers tag their village friends, max 120 characters.
- Must feel like a question only UP/Bihar people would relate to.
- Examples:
  "आपके गाँव में भी ऐसा होता है? Tag करो उसको 👇"
  "Bhojpuri lovers कहाँ से हो? Comment में बताओ 👇"
  "ये देखकर घर याद आ गई? 😄 Tag करो 👇" """;

            case "cursed" -> """
- One fear-amplifying cliffhanger question in Hindi, max 120 characters.
- Must make viewers feel personally involved or scared for their own area.
- Examples:
  "क्या आपके आसपास भी ऐसी जगह है? Comment में बताओ 👇"
  "आगे क्या हुआ होगा? Guess करो 👇"
  "रात में अकेले मत देखना... क्यों? Comment में बताओ 👇" """;

            default -> "- One punchy engagement question, max 120 characters. Make it divisive or opinion-baiting.";
        };
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Returns true if a title is too short or clearly garbage (single word < 8 chars, numbers only, etc.) */
    public static boolean isGarbageTitle(String t) {
        if (t == null) return true;
        String s = t.trim();
        if (s.length() < 8) return true;
        if (s.matches("[0-9.]+")) return true;          // "0.0", "123"
        if (!s.contains(" ") && s.length() < 12) return true; // single short word like "ehhh", "slow", "doro"
        return false;
    }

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
