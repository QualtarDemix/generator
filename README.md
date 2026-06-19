# Viral Video Generator & Distributor

Automatically downloads trending short videos from multiple sources, humanizes metadata using Groq AI, and distributes to multiple platforms via a multi-worker pipeline.

---

## Quick Start

```bash
mvn clean package
./run.sh             # download + upload
./run.sh download    # download only
./run.sh upload      # upload only
./run.sh dashboard   # web dashboard at http://localhost:9090
```

### Dashboard tabs
| Tab | What it shows |
|-----|---------------|
| 🖥 Threads | Per-worker status, platform budget bars (green=ok, blue=full, red=fail, amber=overload), run controls |
| ⬆ Uploads | All uploads grouped by date with thumbnails |
| 📦 Pool | Downloaded videos on disk, upload status per file |
| 📜 History | Per-video cross-platform upload history |
| ⚠️ Failures | All failed uploads with error messages |
| 📊 Platforms | Per-platform upload counts, 7-day sparkbar, worker breakdown, success rate |
| 📡 Live | Real platform data: top videos with thumbnails, views/likes/plays from YouTube/Facebook/Instagram APIs |
| 📈 Analytics | Scientific insights: best hour/day to post, view velocity, engagement rate, tag performance, genre breakdown, weekly trend |

---

## Architecture

```
Content Sources          Pipeline                Upload Targets
─────────────────        ────────────────         ──────────────────
Reddit (12 subs)  ──┐    Download                 YouTube (worker1)
Bluesky           ──┤ -> Dedup/Filter  -> Groq -> YouTube (worker2)
Dailymotion       ──┤    Humanize                 Facebook Reel
Twitch            ──┘    AssignWorker             Facebook Video
                                                  Dailymotion
                                                  Instagram (pending)
                                                  TikTok (pending)
```

- **Workers**: each worker has its own YouTube channel, Google Cloud project (separate 10K quota/day), and token directory
- **Scheduler**: runs 3x/day between 8am–10pm via macOS launchd, minimum 3h gap
- **Metadata**: Groq AI humanizes titles/descriptions/hashtags to avoid exact-copy detection
- **Dedup**: upload tracker prevents re-uploading the same video

---

## Content Sources

| Source | Notes |
|--------|-------|
| **Reddit** | 12 subreddits via RSS (no auth). 8 global + 4 India-focused. 3s delay between subs to avoid 429. |
| **Bluesky** | Public API, no auth |
| **Dailymotion** | Public API |
| **Twitch** | Top clips via API |

### Reddit Subreddits
Global: `nextfuckinglevel`, `PublicFreakout`, `interestingasfuck`, `Unexpected`, `maybemaybemaybe`, `AnimalsBeingBros`, `WatchPeopleDieInside`, `funny`

India-focused (added for Indian audience targeting): `cricket`, `india`, `dankinindia`, `IndianStreetBets`

---

## Platform Status

### YouTube — ACTIVE
- 2 workers, each with separate Google Cloud project (independent 10K units/day quota)
- worker1: Neutral Shots channel
- worker2: Lazy Ninja channel
- Uploads both Shorts and regular videos
- **Earnings**: $125–1,000/month at scale (best earner)

### Facebook — ACTIVE
- Uploads Reels and regular videos
- Uses Graph API v21.0
- **Earnings**: $45–300/month at scale

### Dailymotion — ACTIVE
- Simple REST API, no complex OAuth
- **Earnings**: $50–150/month at scale

### Instagram — ACTIVE (worker2 / Lazy Ninja only)
- Uses local HTTP server + ngrok on port 8090 to serve video for container URL
- ngrok kills existing process on port conflict before starting
- worker2 (`lazyninja111`): userId `17841412838320363`, page access token from Lazy Ninja FB page
- worker1 (Media Neutek): Instagram credentials not set — disabled via empty `userId`/`accessToken`
- Permalink fetched post-publish via `/{mediaId}?fields=permalink` (numeric ID is not a valid URL)
- **Earnings**: too low to prioritize — Reels bonus is invite-only, most accounts earn almost nothing

### TikTok — PENDING REVIEW
- App submitted for review multiple times
- Rejections fixed: website URL, branding (ShortsAI), icon, platform type (Desktop), redirect URI, domain verification
- Current status: resubmitted, awaiting approval
- **Earnings**: $200–800/month at scale — biggest upside if approved
- **Note**: TikTok Creator Rewards requires 10K followers minimum

### Snapchat — BUILT, INACTIVE
- Service exists, not wired into workers
- **Earnings**: $30–100/month, inconsistent
- **Status**: low priority, activate after TikTok/Instagram sorted

### Rumble — BUILT, INACTIVE
- Service exists (`RumbleUploadService.java`)
- No complex approval needed
- **Earnings**: $25–100/month
- **Status**: ready to activate, low effort

### OK.ru — BUILT, INACTIVE
- Service exists (`OkRuUploadService.java`)
- Russia/CIS market
- **Earnings**: $20–80/month
- **Status**: low priority

### Mastodon — BUILT, INACTIVE
- Federated social network, no monetization
- Commented out — not worth the overhead with no earnings

### Bluesky — BUILT, INACTIVE (upload side)
- Decentralized social, no monetization
- Used as a **content source** (downloads from it), but upload is disabled

---

## Platforms Investigated & Rejected

### Bilibili — ABANDONED
- Second largest video platform in China, 300M+ users
- Requires Chinese national ID (身份证) for video uploads — government regulation
- Even with VPN + valid SMS, real-name verification blocks foreign creators
- Only viable path: MCN partnership with a Chinese company
- Selenium uploader exists in `generator-browser/` project — ready if MCN deal happens

### TikTok (China / Douyin) — NOT POSSIBLE
- Domestic Chinese version of TikTok
- Strictly enforces original content — no reposts allowed
- Requires Chinese ID
- Monetization requires MCN + original content

### WeChat / Weibo — NOT POSSIBLE
- Chinese platforms, require Chinese ID and bank account
- No foreign creator monetization path

### Kwai (Kuaishou international) — NOT AVAILABLE IN GERMANY
- 700M+ users, strong in Brazil/SEA/Middle East
- App is technically downloadable in Germany but **creator monetization is not available in Europe** — their fund only operates in Brazil, Mexico, Indonesia, and parts of MENA
- Login blocks German IPs, German phone numbers not accepted for verification
- No public video upload API — only OpenID Connect auth library on GitHub
- Triple dead end: no login + no phone verification + no monetization for European creators
- Only viable if business relocates to Brazil/SEA or a local partner is used

### Twitter/X — NOT WORTH IT YET
- Requires 5M impressions/month minimum for revenue share
- $8/month Twitter Blue subscription cost
- At current scale earns $10–50/month — subscription eats profit
- Revisit at month 8–9 if other platforms are performing

### Josh / Moj / ShareChat — NOT BUILT
- Indian short video platforms
- Small payout, limited international payment support
- Covered indirectly by targeting Indian audience via Reddit subreddits

---

## Earnings Projection (1 channel, all platforms, month 10)

| Platform | Monthly @ M10 | 10-Month Total |
|----------|---------------|----------------|
| YouTube | $125–1,000 | $400–4,000 |
| TikTok | $200–800 | $400–2,500 |
| Facebook | $45–300 | $150–1,000 |
| Instagram | $40–200 | $100–600 |
| Dailymotion | $50–150 | $150–500 |
| Snapchat | $30–100 | $80–300 |
| Rumble | $25–100 | $70–300 |
| **Total** | **$515–2,650** | **$1,350–9,200** |

Realistic landing zone: **$800–1,200/month by month 10** if pipeline runs cleanly.

---

## Local credentials

Copy `secrets.properties.example` to `secrets.properties` and `workers.example.json` to `workers.json` in the project root. Fill in the services you use. Environment variables with the same names override properties. Keep both local files private and rotate any credentials previously committed.

## Workers Config (`workers.json`)

```json
{
  "workers": [
    {
      "id": "worker1",
      "youtube": { "tokenDir": "./tokens/worker1" },
      "facebook": { ... },
      "dailymotion": { ... }
    },
    {
      "id": "worker2",
      "youtube": {
        "tokenDir": "./tokens/worker2",
        "secretsFile": "./tokens/worker2/client_secrets.json"
      }
    }
  ]
}
```

---

## Setup Required

1. `client_secrets.json` — Google OAuth for worker1 YouTube
2. `tokens/worker2/client_secrets.json` — separate Google Cloud project for worker2
3. `tokens/` — YouTube OAuth tokens (auto-generated on first run per worker)
4. `AppConfig.java` — API keys: Groq, Facebook, Dailymotion, Instagram
5. `.env` or environment variables for sensitive credentials

---

## Project Structure

```
src/
  main/java/com/generator/
    OrchestratorMain.java      Single-worker upload entry point
    AccountWorker.java         Multi-worker logic
    Main.java                  Core download + upload pipeline
    DownloadMain.java          Download-only entry point
    config/
      AppConfig.java           All API keys and config constants
      WorkerConfig.java        Per-worker config model
    download/
      RedditApiService.java    Reddit RSS fetcher
      BlueskyApiService.java   Bluesky fetcher
      MediaDownloadService.java  yt-dlp wrapper
    upload/
      YouTubeUploadService.java
      FacebookUploadService.java
      InstagramUploadService.java
      DailymotionUploadService.java
      TiktokUploadService.java
      SnapchatUploadService.java
      RumbleUploadService.java
      OkRuUploadService.java
      MastodonUploadService.java
      BlueskyUploadService.java
    service/
      MetadataHumanizerService.java   Groq AI metadata rewrite
      TrendingHashtagService.java     Google Trends IN hashtags
      ScriptGeneratorService.java
run.sh                  Main pipeline runner
smart_run.sh            Scheduled runner (time + gap checks)
workers.json            Multi-worker configuration
media/
  viral-reels/          Downloaded video pool (auto-cleaned after 2 days)
  smart_run.log         Pipeline run log
tokens/                 OAuth tokens per worker
```

---

## Related Projects

- **`generator-browser/`** — Selenium-based uploader for platforms with no API (Bilibili). Uses persistent Chrome profile. Run: `./run.sh bilibili <video> <title> <desc> <hashtags>`
- **`media-neutek-legal/`** — Landing page for TikTok/Facebook app review (ShortsAI branding)
- **`shorts-ui/`** — Spring Boot demo app (port 8081) for YouTube API compliance screencast
