package com.generator.config;

import java.util.List;
import java.util.Map;

public class AppConfig {

    // ── Paths (relative to project root) ─────────────────────────────────
    public static final String MEDIA_DIR        = "./media";
    public static final String VIRAL_REELS_DIR  = MEDIA_DIR + "/viral-reels";
    public static final String SHORTS_OUTPUT    = MEDIA_DIR + "/shorts_output";
    public static final String UPLOAD_LOG       = MEDIA_DIR + "/upload_log.json";
    public static final String TIKTOK_TOKEN     = MEDIA_DIR + "/tiktok_token.json";
    public static final String WORKERS_CONFIG   = "./workers.json";
    // VideoProcessor: brand assets per worker (optional — processing still runs without them)
    // Place files here:  assets/{workerId}_watermark.png, assets/{workerId}_sting.mp3
    // Shared fallbacks:  assets/watermark.png, assets/sting.mp3
    public static final String ASSETS_DIR       = "./assets";
    public static final String PROCESSED_DIR    = MEDIA_DIR + "/processed";

    // ── Groq (script generation + metadata humanizer) ─────────────────────
    public static final String GROQ_API_KEY  = com.generator.config.Secrets.get("GROQ_API_KEY");
    public static final String GROQ_MODEL    = "llama-3.3-70b-versatile";
    public static final String GROQ_API_URL  = "https://api.groq.com/openai/v1/chat/completions";

    // ── Pexels (background video) ─────────────────────────────────────────
    public static final String PEXELS_API_KEY = com.generator.config.Secrets.get("PEXELS_API_KEY");
    public static final String PEXELS_API_URL = "https://api.pexels.com/videos/search";

    // ── Bluesky downloader API ────────────────────────────────────────────
    public static final String BLUESKY_API_BASE_URL = "https://public.api.bsky.app/xrpc";
    public static final int    BLUESKY_PAGE_SIZE    = 100;

    // ── macOS voiceover ───────────────────────────────────────────────────
    public static final String MACOS_VOICE = "Samantha";
    public static final int    VOICE_SPEED = 175;

    // ── Platform upload limits (shared across all workers) ────────────────
    public record PlatformConfig(int dailyMax, int perRunMax) {}

    public static final Map<String, PlatformConfig> PLATFORM_LIMITS = Map.of(
        // YouTube quota = 10K units/day per project (per worker — each has its own GCP project).
        // videos.insert = 1600 units. 5 Shorts + 2 Videos = 11200 units — slightly over 10K; monitor quota.
        "youtube-short",  new PlatformConfig(1,  1),
        "youtube-video",  new PlatformConfig(1,  1),
        "instagram-reel", new PlatformConfig(4,  3),
        "facebook-reel",  new PlatformConfig(4,  3),
        "facebook-video", new PlatformConfig(3,  2),
        "dailymotion",    new PlatformConfig(5,  3)  // 5/day per worker × 3 workers = 15 total; watch DM rate-limit (~12-15/day across accounts)
        // "snapchat",    new PlatformConfig(3,  1)  // disabled — awaiting Snap API allowlisting
    );

    // Maximum video duration (seconds) for short-form platforms
    public static final Map<String, Integer> PLATFORM_MAX_SECS = Map.of(
        "youtube-short",  60,
        "instagram-reel", 90,
        "facebook-reel",  60
    );

    // ── Snapchat ──────────────────────────────────────────────────────────
    /** App ID from Snap Kit Developer Portal */
    public static final String SNAPCHAT_APP_ID       = com.generator.config.Secrets.get("SNAPCHAT_APP_ID");
    /** Snapchat Business API OAuth Client ID */
    public static final String SNAPCHAT_CLIENT_ID     = com.generator.config.Secrets.get("SNAPCHAT_CLIENT_ID");
    /** OAuth client secret */
    public static final String SNAPCHAT_CLIENT_SECRET = com.generator.config.Secrets.get("SNAPCHAT_CLIENT_SECRET");
    public static final String SNAPCHAT_REDIRECT_URI = "https://cosponsor-subsoil-purr.ngrok-free.dev/api/snapchat/callback";
    public static final String SNAPCHAT_TOKEN        = MEDIA_DIR + "/snapchat_token.json";

    // ── TikTok ────────────────────────────────────────────────────────────
    public static final String TIKTOK_CLIENT_KEY    = com.generator.config.Secrets.get("TIKTOK_CLIENT_KEY");
    public static final String TIKTOK_CLIENT_SECRET = com.generator.config.Secrets.get("TIKTOK_CLIENT_SECRET");
    public static final String TIKTOK_REDIRECT_URI  = "https://medianeutek1.github.io/media-neutek-legal/callback";

    // ── Social channel links (appended to Bluesky/Mastodon posts) ────────
    public static final String YOUTUBE_CHANNEL_URL = "";   // e.g. https://youtube.com/@yourchannel
    public static final String FACEBOOK_PAGE_URL   = "";   // e.g. https://facebook.com/yourpage
    public static final String INSTAGRAM_PAGE_URL  = "";   // e.g. https://instagram.com/yourhandle

    // ── OK.ru ─────────────────────────────────────────────────────────────
    public static final String OKRU_APP_ID     = com.generator.config.Secrets.get("OKRU_APP_ID");   // numeric application ID
    public static final String OKRU_APP_KEY    = com.generator.config.Secrets.get("OKRU_APP_KEY");   // public key (application_key)
    public static final String OKRU_APP_SECRET = com.generator.config.Secrets.get("OKRU_APP_SECRET");   // secret key (application_secret_key)
    public static final String OKRU_TOKEN      = MEDIA_DIR + "/okru_token.json";

    // ── YouTube category IDs per niche ───────────────────────────────────
    // 10=Music  17=Sports  22=People&Blogs  23=Comedy  24=Entertainment  27=Education
    public static final java.util.Map<String, String> NICHE_YOUTUBE_CATEGORY = java.util.Map.of(
        "cricket",  "17",   // Sports
        "bhojpuri", "10",   // Music
        "comedy",   "23",   // Comedy
        "cursed",   "22"    // People & Blogs — paranormal/mystery/folklore
        // all other niches fall back to "24" (Entertainment) in AccountWorker
    );

    // ── Niche routing — keyword clusters per worker niche ────────────────
    // Used by AccountWorker to match video's discoveredVia against worker's niche.
    // Add more synonyms here as content evolves — the pool claim predicate checks
    // if discoveredVia contains ANY keyword in the cluster (case-insensitive).
    public static final java.util.Map<String, java.util.List<String>> NICHE_KEYWORDS =
        java.util.Map.of(
            "cricket",  java.util.List.of(
                "cricket", "ipl", "dhoni", "virat", "virat kohli", "rohit",
                "rohit sharma", "t20", "odi", "bcci", "wicket",
                "ipl cricket", "india cricket", "ms dhoni", "kohli"),
            "bhojpuri", java.util.List.of(
                "bhojpuri", "haryanvi", "haryana", "arkestra", "sapna",
                "stage show", "bhojpuri stage", "bhojpuri song", "bhojpuri dance",
                "bhajan", "gana", "haryanvi dance", "haryanvi song"),
            "cursed",   java.util.List.of(
                "haunted", "ghost", "paranormal", "mystery", "cursed",
                "supernatural", "horror", "bhangarh", "folklore", "legend",
                "mysterious", "unexplained", "dark history", "india horror",
                "real ghost", "haunted fort", "ghost story"),
            "comedy",   java.util.List.of(
                "funny", "comedy", "prank", "meme", "laugh", "joke",
                "fail", "india funny", "desi comedy", "reaction", "skit", "roast")
        );

    // ── Topic pool (for original Shorts generator) ────────────────────────
    public static final List<String> TOPIC_POOL = List.of(
        "a secret about [famous place] they don't want you to know",
        "what happens to your body after you die",
        "the real reason why you can't remember being a baby",
        "a scientific fact about sleep that will change your routine",
        "why your brain is lying to you every single day",
        "a shocking fact about how much time you waste on your phone",
        "a surprising fact about how little sleep billionaires get",
        "a mind blowing fact about how much water you should drink",
        "a fact about money that schools never teach you",
        "a surprising truth about why diets never work",
        "a shocking fact about what successful people do before 6am",
        "a controversial fact about social media and mental health",
        "a surprising fact about why you feel tired all the time",
        "a psychology fact about why you procrastinate",
        "a fact about why you feel anxious for no reason",
        "the most incredible human achievement most people never heard of",
        "a surprising fact about how the human brain rewires itself"
    );
}
