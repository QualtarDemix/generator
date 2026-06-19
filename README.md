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
- worker1: Media Neutek (`medianeutek1`) — Shorts + regular videos
- worker2: Lazy Ninja (`lazyninja111`) — Shorts + regular videos
- Uploads both Shorts and regular videos
- **Monetization**: YouTube Partner Program (YPP) — ad revenue share
- **Minimum to monetize**: 1,000 subscribers + 4,000 watch hours OR 10M Shorts views (90 days)
- **CPM range**: $0.50–$4 (Shorts), $2–$8 (regular, varies by niche/geography)
- **Payout**: monthly via AdSense, min $100 threshold
- **Earnings**: $125–1,000/month at scale (best earner across all platforms)

### Facebook — ACTIVE
- Uploads Reels and regular videos to Facebook Pages
- Uses Graph API v21.0
- **Monetization**: In-stream ads (regular videos) + Reels Play bonus
- **Minimum to monetize (In-stream ads)**: 10,000 page followers + 600,000 total minutes viewed in last 60 days
- **Minimum to monetize (Reels bonus)**: Invite-only; Facebook selects accounts
- **CPM range**: $0.50–$3 (Reels), $1–$5 (in-stream, US/EU traffic pays more)
- **Payout**: monthly via bank transfer or PayPal, min $100 threshold
- **Earnings**: $45–300/month at scale

### Dailymotion — ACTIVE
- Simple REST API, no complex OAuth
- **Monetization**: Dailymotion Partner Program (DPP) — ad revenue share on views
- **Minimum to monetize**: Apply to DPP at any follower count; approval usually within 1–2 weeks
- **CPM range**: $0.50–$2 (lower than YouTube, but no strict follower requirement)
- **Payout**: monthly via PayPal or wire, min $100 threshold
- **Earnings**: $50–150/month at scale

### Instagram — ACTIVE (both workers)
- Uses local HTTP server + ngrok on port 8090 to serve video for container URL
- ngrok kills existing process on port conflict before starting
- worker1 (Media Neutek / `medianeutek1`): userId `17841433638931727`
- worker2 (Lazy Ninja / `lazyninja111`): userId `17841412838320363`
- Permalink fetched post-publish via `/{mediaId}?fields=permalink`
- **Monetization**: Reels Play bonus (invite-only) + badges in Live
- **Minimum to monetize**: No hard threshold, but invite only; most accounts with <100K followers earn nothing from Reels
- **CPM range**: effectively $0 for most accounts until invited into bonus program
- **Payout**: monthly via bank, min $25
- **Earnings**: $40–200/month at scale — low priority until account size grows

### TikTok — PENDING REVIEW
- App submitted for review multiple times
- Rejections fixed: website URL, branding (ShortsAI), icon, platform type (Desktop), redirect URI, domain verification
- Current status: resubmitted, awaiting approval
- **Monetization**: Creator Rewards Program (replaces Creator Fund in 2024)
- **Minimum to monetize**: 10,000 followers + 100,000 views in last 30 days; account must be 18+
- **CPM range**: $0.40–$1 per 1,000 views (Creator Rewards is ~5–8x higher than old Creator Fund)
- **Payout**: via TikTok Wallet → bank/PayPal, min $10
- **Earnings**: $200–800/month at scale — biggest upside if API approved
- **Blocker**: TikTok Developer API review pending; Creator Rewards requires 10K followers first

### Snapchat — BUILT, INACTIVE
- Service class exists (`SnapchatUploadService.java`), not wired into workers
- **Monetization**: Snap Star Collab Studio / Story Ads revenue share — invite only
- **Minimum to monetize**: Snap Stars program is highly selective; effectively requires 50K+ followers and Snap's invitation
- **CPM range**: $1–$5 (inconsistent, US-heavy audience performs best)
- **Payout**: monthly, min $100
- **Earnings**: $30–100/month, inconsistent
- **Status**: low priority, activate after TikTok/Instagram sorted

### Rumble — BUILT, INACTIVE
- Service class exists (`RumbleUploadService.java`)
- No complex approval needed — easier monetization entry than YouTube
- **Monetization**: Rumble License (they pay upfront per video) + ad revenue share
- **Minimum to monetize**: No follower minimum for Rumble License; ad share available after approval
- **CPM range**: $1–$10 (varies wildly; Rumble pays flat license fees for viral videos)
- **Payout**: via PayPal, min $50
- **Earnings**: $25–100/month
- **Status**: ready to activate, low effort

### OK.ru — BUILT, INACTIVE
- Service class exists (`OkRuUploadService.java`)
- Russia/CIS market (300M+ registered users, majority Russian-speaking)
- **Monetization**: Partner Program — ad revenue share on video views
- **Minimum to monetize**: Apply after verification; no strict public follower minimum
- **CPM range**: $0.20–$1 (lower CPM, but CIS audience is large)
- **Payout**: via wire transfer or Yandex Money
- **Earnings**: $20–80/month
- **Status**: low priority — Russian payment rails complex post-2022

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

## Earnings Projection (per channel, all platforms active, month 10)

| Platform | Status | CPM Range | Min to Earn | Monthly @ M6 | Monthly @ M10 | 10-Month Total | Key Blocker |
|----------|--------|-----------|-------------|--------------|---------------|----------------|-------------|
| **YouTube** | ACTIVE | $0.50–$8 | 1K subs + 4K hrs OR 10M Shorts views | $30–200 | $125–1,000 | $400–4,000 | YPP threshold |
| **TikTok** | PENDING API | $0.40–$1 | 10K followers + 100K views/30d | $0 | $200–800 | $400–2,500 | API review + 10K followers |
| **Facebook** | ACTIVE | $0.50–$5 | 10K followers + 600K min viewed/60d | $10–80 | $45–300 | $150–1,000 | 10K page followers |
| **Instagram** | ACTIVE | $0–$2 | Invite-only Reels bonus | $0–20 | $40–200 | $100–600 | Invite only, <100K earns nothing |
| **Dailymotion** | ACTIVE | $0.50–$2 | DPP approval (easy) | $15–60 | $50–150 | $150–500 | None (easiest to monetize) |
| **Snapchat** | BUILT/INACTIVE | $1–$5 | Snap Stars invite | $0 | $30–100 | $80–300 | Invite only, 50K+ followers needed |
| **Rumble** | BUILT/INACTIVE | $1–$10 | No minimum | $10–40 | $25–100 | $70–300 | None (activate anytime) |
| **OK.ru** | BUILT/INACTIVE | $0.20–$1 | Partner approval | $5–20 | $20–80 | $50–200 | Russian payment rails |
| **Total (active)** | — | — | — | **$55–360** | **$260–1,750** | — | |
| **Total (all)** | — | — | — | **$65–420** | **$515–2,730** | **$1,400–9,300** | |

### CPM Notes
- **CPM** = cost per 1,000 ad impressions (what advertisers pay). Creator receives ~45–55% of this.
- US/EU/AU traffic pays 3–10x more than IN/SEA traffic. Our India-focused subreddits drive volume but lower CPM.
- Shorts CPM ($0.50–$1.50) is much lower than regular video CPM ($2–$8) — but Shorts drive subscriber growth faster.
- Rumble pays a flat **license fee** per viral video (can be $50–$500 for a single clip) on top of ad share.

### Milestone Summary
| Milestone | Target | Estimated Month |
|-----------|--------|-----------------|
| YouTube YPP eligible | 1K subs + 4K watch hrs | M4–M6 |
| TikTok monetization eligible | 10K followers | M5–M8 (if API approved) |
| Facebook In-stream ads eligible | 10K page followers + 600K min | M6–M9 |
| Rumble revenue share active | Activate now (no minimum) | M1 |
| Full stack earning | All active platforms monetizing | M8–M12 |

Realistic landing zone: **$800–1,200/month by month 10** (2 workers, all active platforms).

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
