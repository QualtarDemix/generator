# Viral Video Generator & Distributor

Automatically downloads trending short videos from multiple sources, humanizes metadata using Groq AI, and distributes to multiple platforms via a multi-worker pipeline.

---

## Strategy: Current State, Why It's Changing, and What Comes Next

### Current Strategy — "Views Machine" (Phase 0)

The current pipeline is engineered well but strategically naive. Here is exactly what it does and why it has a ceiling:

**What it does:**
- Pulls the top-viewed TikTok videos across 4 fixed Indian niches + up to 5 injected Google Trends keywords
- Downloads the raw `.mp4` and thumbnail as-is, no visual modification
- Groq AI rewrites the title and description to avoid *text* duplicate detection
- 3 workers each upload to YouTube, Facebook, Instagram, and Dailymotion independently
- All 3 workers pull from the same video pool, meaning the same source `.mp4` gets uploaded by all three

**Why this has a ceiling — three hard problems:**

**Problem 1 — Perceptual Hash Suppression (the existential one)**

YouTube, Instagram, and Facebook use perceptual hashing (pHash) plus scene and audio fingerprinting on every uploaded video. When all 3 workers upload the same raw TikTok file, the platforms see three channels posting an identical pixel stream. They don't send a warning — they silently throttle distribution across all three channels at the algorithm level. The Shorts stop escaping the initial test batch (Wave 1: 500–2,000 impressions). Without breaking this hash, the channels will be flagged as a "repost network" and likely receive "reused content" strikes within 6–9 months, before any channel reaches YPP.

**Problem 2 — Schizophrenic Channel Identity**

YouTube builds an "Audience Profile" per channel. If Monday's upload is a cricket clip and Tuesday's is a Bhojpuri stage show, the algorithm doesn't know which demographic to serve the channel to. It keeps testing random audiences, getting mediocre results, and never graduates to higher impression waves. A channel needs 4–8 weeks of niche-consistent uploads before the algorithm locks in an audience and starts routing content to the right people automatically.

**Problem 3 — Zero Brand Recall, Zero Subscription Signal**

The current uploads give viewers no reason to subscribe. The title is a rewritten copy of someone else's content, there is no visual identity on the video, and there is no call to action. A viewer who watches the video has no idea they just watched content from a specific channel. The sub conversion rate on raw reposts with no brand signal sits at approximately 0.02–0.05% — meaning roughly 1 subscriber per 2,000–5,000 views.

**The result in numbers:**

```
Current state (estimated):
  Impressions per Short:      ~1,500  (suppressed as repost network)
  Swipe-away rate:            ~88%
  Views per Short:            ~180
  5 Shorts/day per channel:   ~900 views/day
  Sub conversion rate:        0.02–0.05%
  Subscribers/month:          ~4–6 across all 3 channels combined
  Path to 1,000 subs (YPP):  Never — channel terminated first
```

---

### New Strategy — "Subscriber Fortress" (Phase 1–6)

The shift is from optimising for *impressions per video* to building *channel authority per niche*. Three changes do 90% of the work. Everything else is a multiplier on top.

#### The Three Core Changes

**Change 1 — Break the hash (FFmpeg Visual Transmutation)**

Before any video is uploaded, it passes through a new `VideoProcessor` step that applies randomised, barely-perceptible visual modifications:

- Random crop of 10–20px off edges, scaled back to 1080×1920 — breaks pixel hash
- 50% chance of horizontal mirror flip — completely changes hash signature
- Semi-transparent channel watermark (top-left corner, 0.75 opacity, entire duration) — builds brand recall
- 3-second brand audio sting at the start — breaks audio fingerprint

Each worker now uploads a visually and audibly distinct file. The repost network flag is broken. Channels are evaluated independently by the algorithm.

**Change 2 — Lock each worker to one niche**

- Worker 1: Cricket and sports only. Google Trends injection filtered to sports semantic cluster (IPL, World Cup, Dhoni, etc.)
- Worker 2: Bhojpuri and Haryanvi music/dance only. Trends filtered to music/entertainment cluster.
- Worker 3: Desi comedy and viral clips only. Trends filtered accordingly.

After 4–6 weeks of consistent niche uploads, the algorithm builds a stable audience profile per channel. It knows which demographic to serve. Impressions per Short jump from ~1,500 to ~8,000–12,000 because the right audience is being targeted instead of random testing.

**Change 3 — Conversion-first metadata**

The Groq prompt is rewritten from defensive ("avoid duplicate detection") to offensive ("convert viewers to subscribers"). Every title gets a curiosity gap hook, an emotional trigger in the first 5 words, and a direct CTA at the end. Every upload includes a pinned-comment script that asks a divisive question to spike engagement signals.

#### Expected Numbers After Full Strategy

| Timeframe | What's live | Views/day (per channel) | Subs/month (combined) |
|-----------|-------------|------------------------|----------------------|
| Now | Nothing | ~900 | ~5 |
| Month 1 | Hash fix + new prompt | ~700 | ~75 |
| Month 2 | + Niche lock taking effect | ~1,800 | ~290 |
| Month 3 | Niche authority building | ~3,500 | ~690 |
| Month 4 | Compounding | ~6,000 | ~1,350 |
| Month 5 | Occasional Wave 4 breakouts | ~9,000 | ~2,270 |
| Month 6 | First channel crosses 1,000 subs | — | **YPP eligible** |

**Time to first YPP:**
- Before strategy: Never (reused content strikes kill channels first)
- Hash fix + prompt only: ~14 months
- Full strategy: **~5–6 months**

The ~200x improvement in monthly subscriber rate is almost entirely driven by three things in order of impact: (1) breaking the pHash so channels stop being suppressed, (2) niche locking so the algorithm builds an audience profile, (3) CTA in metadata so viewers are actually asked to subscribe.

#### Remaining Phases (Secondary Multipliers)

- **Playlist / Episode Series** — organises uploads into numbered series; watch-time from returning subscribers counts as session time, the #1 YouTube ranking signal in 2026
- **Staggered scheduling** — uploads at 8 AM / 12 PM / 4 PM IST instead of burst; trains subscribers to expect content at specific times
- **SCR Feedback Loop** — after 60 days of data, cross-references subscriber gain per video back to `discoveredVia` keyword; dynamically re-weights keyword budget toward the highest-converting niche signals

#### Implementation Order

| Priority | Change | Effort | Reason |
|----------|--------|--------|--------|
| 1 | FFmpeg Visual Transmutation (`VideoProcessor.java`) | 1 day | Existential — without this, channels get terminated |
| 2 | Conversion-first Groq prompt | 15 min | Highest ROI per minute of work |
| 3 | Niche-locked worker routing | 2–3 hours | Unlocks algorithm audience profiling |
| 4 | Playlist / episode numbering | 2–3 hours | Session time multiplier |
| 5 | Staggered upload scheduling | 1–2 hours | Consistency signal |
| 6 | SCR feedback loop + dashboard | Week 3+ | Needs 60 days of subscriber data first |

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
| 📦 Pool | **All-time** downloaded video history — on-disk videos normal, deleted videos greyed out with "deleted" badge; `discoveredVia` label shows which keyword found each video |
| 📜 History | Per-video cross-platform upload history with source platform icon |
| ⚠️ Failures | Failed uploads with thumbnail, worker display name, source icon, truncated error + expand; filterable by worker and platform |
| 📊 Platforms | Per-platform upload counts, 7-day sparkbar, worker breakdown, success rate |
| 📡 Live | Real platform data: top videos with thumbnails, views/likes/plays from YouTube/Facebook/Instagram APIs |
| 📈 Analytics | Inline SVG charts (cumulative views + views by date); best hour/day to post, view velocity, engagement rate, tag performance, genre breakdown, weekly trend |

---

## Architecture

```
Download pipeline                                Upload pipeline
────────────────────────────────────────         ──────────────────────────────────────────
google_trends.py                                 Worker 1 → YouTube / Facebook / Instagram / Dailymotion
  India real-time trends  (pn=IN)  ──┐          Worker 2 → YouTube / Facebook / Instagram / Dailymotion
  Global real-time trends (pn=US)  ──┤          Worker 3 → YouTube / Facebook / Instagram / Dailymotion
  India weekly trends               ──┤
  Global weekly trends              ──┘
       ↓ top 3 today + top 2 week = up to 5 trending keywords

tiktok_search.py
  Fixed:    bhojpuri           ──┐
  Fixed:    haryanvi dance     ──┤  blended with trending keywords
  Fixed:    india cricket      ──┤
  Fixed:    india funny video  ──┤
  Trending: [top daily term]   ──┤  (e.g. "FIFA", "IPL Final")
  Trending: [top weekly term]  ──┤
  ...up to 9 keywords total    ──┘
       ↓ up to 9 × 20 = ~180 candidates (metadata only)
       ↓ skip already-on-disk (by postId)
       ↓ sort by views globally → top 20
       ↓ yt-dlp download + thumbnail save
       ↓ each video tagged with discoveredVia (keyword + type)
       ↓ Groq AI humanize title/desc/tags
       ↓ upload to all platforms per worker
             └─ FB ↔ Instagram exclusive per worker (never both)
```

- **Download source**: TikTok keyword search via `TikTokApi` Python library + Playwright Chromium
- **Trending signals**: `google_trends.py` blends India + Global real-time and weekly trending searches; top daily/weekly terms are injected as extra search keywords alongside fixed ones — ensures trending events (FIFA, IPL, elections) are never missed
- **Workers**: 3 workers, each with its own accounts and upload log (no shared writes)
- **Exclusive platforms**: same worker never uploads to both Facebook AND Instagram (Meta detects cross-posting and suppresses reach)
- **Scheduler**: runs via macOS launchd, daily
- **Metadata**: Groq AI humanizes titles/descriptions/hashtags to avoid exact-copy detection
- **Thumbnails**: downloaded locally at download time (TikTok CDN URLs expire within hours); backfilled for already-on-disk videos
- **Dedup**: per-worker upload tracker prevents re-uploading the same video; pool shows full all-time history (deleted files greyed out)

---

## Content Sources

Target demographic: **Indian male 18–30**. Content priority: Bhojpuri/Haryanvi dance, cricket, viral comedy.

| Source | Status | Notes |
|--------|--------|-------|
| **TikTok** | ✅ ACTIVE (download) | Keyword search via `TikTokApi` + Playwright. 4 queries × 30 = 120 candidates, sorted by views, top 15 downloaded |
| **Dailymotion** | ❌ DROPPED | HTTP 400 issues with duration filters; content quality inconsistent; replaced by TikTok |
| **Reddit** | ❌ DROPPED | Persistent 429 rate limiting on all subreddits |
| **Twitter/X** | ❌ BLOCKED | API search requires paid tier ($100/month). Guest token dead |
| **Bluesky** | ❌ DROPPED | Western content; Indian content sparse |

### TikTok Search Keywords

**Fixed keywords** (always run):
| Keyword | Niche |
|---------|-------|
| `bhojpuri` | Bhojpuri songs, stage shows, dance — massive Indian audience |
| `haryanvi dance` | Haryanvi arkestra, Sapna Choudhary-style content |
| `india cricket viral` | Cricket moments, celebrations — huge engagement |
| `india funny video` | Desi comedy, viral clips |

**Trending keywords** (dynamic, injected each run):
| Source | Count | Example |
|--------|-------|---------|
| India real-time trends (`pn=IN`) | top 3 | "FIFA World Cup", "IPL Final" |
| Global real-time trends (`pn=US`) | top 3 | "Champions League", "Viral Dance" |
| India weekly trends | top 2 | "Sapna Choudhary", "Bigg Boss" |
| Global weekly trends | top 2 | "Taylor Swift", "Copa America" |

Each video is tagged with `discoveredVia` (e.g. `"bhojpuri [fixed]"` or `"FIFA World Cup [trending-today]"`) — visible in the Pool tab.

### Pipeline Details
- `google_trends.py` — fetches India + Global real-time and weekly trending searches via `pytrends`; outputs JSON `{today:[...], week:[]}`; requires `pip3 install pytrends`
- `tiktok_search.py` — Python script using `TikTokApi` library, calls TikTok's internal search API; accepts `--keywords` and `--keyword-types` args; each result line includes `keyword` + `keywordType`
- Requires: `pip3 install TikTokApi pytrends && python3 -m playwright install chromium`
- No `ms_token` needed currently (anonymous sessions work)
- Filters: max 90s duration, dedup by postId, sort by view count globally across all queries
- Download target: top 20 videos per run (covers 3 workers × 5 videos + buffer)

---

## Twitter/X API Credentials

Stored for future use (search requires Basic tier — $100/month to activate).

```
Bearer Token:    AAAAAAAAAAAAAAAAAAAAACiN9wEAAAAAq%2BB4K5e%2FKB4m4xQu%2FiP%2FU98909s%3DGHKeLKwmoowsV4U0Fvkoqo707YUDWq4vt8mkrkSY9jIsU5yAEx
Consumer Key:    drGwte07Q2dft6NeRQH6uaSnr
Consumer Secret: TnGCMLp7t9jc29pJcrhwAb4XeVA1Wb3loSDJ5Ssa1NYu9tG6gM
Access Token:    2060686094727806977-31T6Mm1jMT5KImiOySEDY48AKbIWBd
Access Secret:   KtdkhGFvfAaSBOiOs9lWOsEpNEqyWyYPLHv5nPLn0Tfph
```

When activated, target queries: `#HaryanviSong`, `#BhojpuriSong`, `#SapnaChoudhary`, `#ItemSong`, `#DesiGirl`, `#BollywoodHot`, `#ViralIndia`, `#BJP`, `#Modi`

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
      TikTokApiService.java    Calls tiktok_search.py, parses JSON, builds VideoPost list
      MediaDownloadService.java  yt-dlp wrapper + local thumbnail downloader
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
tiktok_search.py        TikTok keyword search (TikTokApi + Playwright); accepts --keyword-types arg
google_trends.py        Fetches India + Global real-time + weekly trending searches via pytrends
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
