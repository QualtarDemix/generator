package com.generator.config;

import java.util.List;

public class AppConfig {

    // ── Paths (relative to project root) ─────────────────────────────────
    public static final String MEDIA_DIR        = "./media";
    public static final String VIRAL_REELS_DIR  = MEDIA_DIR + "/viral-reels";
    public static final String SHORTS_OUTPUT    = MEDIA_DIR + "/shorts_output";
    public static final String UPLOAD_LOG       = MEDIA_DIR + "/upload_log.json";
    public static final String TIKTOK_TOKEN     = MEDIA_DIR + "/tiktok_token.json";
    public static final String DAILYMOTION_TOKEN = MEDIA_DIR + "/dailymotion_token.json";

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

    // ── Dailymotion ───────────────────────────────────────────────────────
    public static final String DAILYMOTION_API_KEY    = com.generator.config.Secrets.get("DAILYMOTION_API_KEY");
    public static final String DAILYMOTION_API_SECRET = "[redacted]";
    public static final String DAILYMOTION_USERNAME   = "medianeutek@yahoo.com";
    public static final String DAILYMOTION_PASSWORD   = com.generator.config.Secrets.get("DAILYMOTION_PASSWORD");
    public static final String DAILYMOTION_CHANNEL_ID = "media_neutek_yahoo";

    // ── Facebook ─────────────────────────────────────────────────────────
    public static final String FACEBOOK_PAGE_ID          = "1166888166505609";
    public static final String FACEBOOK_USER_TOKEN        = "[redacted]";
    public static final String FACEBOOK_PAGE_ACCESS_TOKEN = com.generator.config.Secrets.get("FACEBOOK_PAGE_ACCESS_TOKEN");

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
