# Viral Video Generator & Distributor

Automatically downloads trending short videos from multiple sources, humanizes metadata using Groq AI, and distributes to multiple platforms via a multi-worker pipeline.

---

## Strategy History

### Phase 1 — "Views Machine" (before Jun 2025)

**What it was:**
- TikTok only, 4 fixed keywords, no trending signals
- Raw `.mp4` uploaded as-is — same pixel stream across all 3 workers
- Workers picked any video regardless of niche — mixed content per channel
- Generic Groq title rewrite, no CTA, no pinned comment
- Uploaded to YouTube + Mastodon only

**Why it failed:**
- YouTube/Facebook/Instagram use perceptual hashing (pHash). All 3 workers uploading the same raw file = silent throttle across all channels. Videos never escaped the initial test batch.
- Mixed content = algorithm can't build a channel audience profile. Keeps testing random demographics and never locks in.
- No CTA = no subscribe signal. Sub conversion rate: ~0.02–0.05% (1 sub per 2,000–5,000 views).

```
Phase 1 numbers (estimated):
  Impressions per Short:     ~1,500
  Views per Short:           ~180
  Sub conversion rate:       0.02–0.05%
  Subscribers/month:         ~4–6 across all 3 channels
  Path to YPP:               Never (reused content strikes first)
```

---

### Phase 2 — "Subscriber Fortress" (Jun 2025)

**What changed:**
- Added Dailymotion as second download source
- Added YouTube India trending + Google Trends injection as keyword signals
- Added FFmpeg mutation (random crop/flip/watermark/audio sting) — unique fingerprint per upload, breaks pHash detection
- Added per-worker niche lock: cricket / bhojpuri+haryanvi / cursed
- Added per-worker Groq persona with subscriber-conversion title formula and pinned comment
- Added Instagram, Facebook, Dailymotion upload platforms
- Upload volume: 5 shorts + 2 videos + 4 IG reels + 4 FB reels + 3 FB videos + 5 DM = 23 per worker/day, 69 total

**Issues that emerged:**
- Workers running only 1 video per session — `pool.release()` never called after successful upload, so each video was permanently locked after first platform
- Workers running only one at a time — WorkerScheduler catchup gap was 3 min, workers never overlapped properly
- Pool pollution: Google Trends injected off-niche keywords (Adele, Copa America, Taylor Swift) — contaminating Indian niche content channels
- Duplicate titles: Groq cursed formula too rigid ("UP ke is gaon mein 2019") — every cursed video got same title
- Same video uploaded by multiple workers to same platform — no cross-worker dedup
- Blank/garbage titles: "ehhh", ".", "slow", "0.0" — Groq returning junk on low-quality input
- Download never re-triggered when pool had files but all were already uploaded
- Worker3 (Percolator) not uploading at all — stuck waiting for niche pool that was always exhausted

---

### Phase 3 — "Niche Lock + Bug Fixes" (Jul 2025)

**Date: 2026-07-05**

All issues from Phase 2 fixed. Key changes:

**Architecture fixes:**
- `pool.release()` called after every successful upload — video can now be reused across platforms and sessions
- `availableCountForNiche()` added to SharedPool — counts niche-eligible videos correctly
- Download re-trigger: if `totalOk == 0` at end of run, background download fires immediately
- Download wait extended from 60×5s (5 min) to 240×5s (20 min) — enough time for full download cycle
- WorkerScheduler catchup gap: 3 min → 22 min — workers now properly staggered

**Content quality fixes:**
- Removed Google Trends injection entirely — no more off-niche pollution
- Removed YouTube trending injection — was pulling unrelated viral content
- Worker2 (Bhojpuri): replaced haryanvi with pure bhojpuri content only
- `filterNicheMatchedCandidates()` added in Main.java — drops any downloaded video not matching any niche keyword before adding to pool
- TikTok fixed keywords reduced to 2 per niche, pure and focused:
  - Cricket: `"virat kohli ipl"`, `"dhoni cricket"`
  - Bhojpuri: `"bhojpuri"`, `"bhojpuri song"`
  - Cursed: `"haunted india ghost story"`, `"india paranormal mystery"`
- Dailymotion evergreen keywords updated to pure bhojpuri only

**Deduplication fixes:**
- `isUploadedByAnyOtherWorker()` — checks all other worker upload logs before claiming a video for any platform
- `EXCLUSIVE_PLATFORMS` map made public — prevents same video on youtube-short AND youtube-video, or facebook + instagram on same worker
- `getUsedTitles(platform)` in SimpleTracker — tracks all titles used per platform
- Title collision check: if Groq generates a title already used on that platform, re-humanizes with used titles injected into prompt

**Metadata quality fixes:**
- `isGarbageTitle()` — detects single short words, numbers-only, blank, emoji-only titles
- Garbage input titles replaced with `"[niche] viral video"` before sending to Groq
- Groq output validated: if output is garbage, retries at temperature=1.0
- `buildUserPrompt()` updated: injects "TITLES ALREADY USED" block into Groq prompt so it generates fresh titles

**YouTube channel fixes:**
- YouTube upload frequency reduced: 5 shorts + 2 videos → **1 short + 1 video per day per worker**
- Bhojpuri worker: `setDefaultLanguage("hi")` — signals Hindi-language audience to YouTube
- All workers: `setMadeForKids(false)` — MFK kills comments and recommendations
- Channel country set to India (done manually in YouTube Studio for all 3 channels)
- Channel niche keywords added in YouTube Studio (done manually)

**Infrastructure fixes:**
- LaunchAgent `com.generator.smartrun.plist` replaced with `com.generator.dashboard.plist`
- DashboardMain now runs permanently with `KeepAlive=true, RunAtLoad=true`
- OrchestratorMain no longer revives every hour via cron
- Dashboard "Run" button triggers pipeline directly via DashboardMain → no external process needed

---

## Current State (2026-07-05)

### Workers

| Worker | Channel | Niche | Upload platforms |
|--------|---------|-------|-----------------|
| worker1 | Media Neutek | Cricket | YouTube, Facebook, Dailymotion |
| worker2 | Lazy Ninja | Bhojpuri | YouTube, Instagram, Facebook, Dailymotion |
| worker3 | Percolator | Cursed (haunted India) | YouTube, Facebook, Dailymotion |

### Daily Upload Budget

| Platform | Per worker/day | 3 workers total/day |
|----------|---------------|---------------------|
| YouTube Short | 1 | 3 |
| YouTube Video | 1 | 3 |
| Instagram Reel | 4 | 4 (worker2 only) |
| Facebook Reel | 4 | 12 |
| Facebook Video | 3 | 9 |
| Dailymotion | 5 | 15 |
| **Total** | **~18** | **~46** |

### Download Sources

- **TikTok** — 2 fixed keywords per niche × 3 niches = 6 total searches, top 15 downloaded
- **Dailymotion** — same 6 niche keywords, top 10 downloaded

No Google Trends. No YouTube trending. Pure niche keywords only.

Each video tagged with `discoveredVia` at download time. Workers only claim niche-matched videos.

### Per-Worker Title Formula

**worker1 — Media Neutek (Cricket):**
> System persona: "Bold, opinionated cricket analyst who says what nobody else will."
> Title formula: debate-bait / hot-take format
> - `"[Bold claim about player or team] | [Cricket keyword]"`
> Pinned comment: opinion poll ("Do you agree? Drop YES or NO below")

**worker2 — Lazy Ninja (Bhojpuri):**
> System persona: "Bhojpuri viral content copywriter for UP/Bihar/MP viewers."
> Title formula: Hindi/Hinglish cultural framing with emotional hooks
> - Always includes "Bhojpuri" or "भोजपुरी" to lock niche identity
> Pinned comment: Hindi question that makes viewers tag their village friends

**worker3 — Percolator (Cursed/Horror):**
> System persona: "Hindi paranormal/horror copywriter — EVERY clip is reframed as a real documented incident."
> Title formula: location/year specificity + cliffhanger cut-off + "real incident" signal
> - `"[Location] में [Year] में जो हुआ वो आज तक... | असली घटना"`
> Pinned comment: fear-amplifying cliffhanger in Hindi

### Subscriber Projections (per worker, ~500K views/month each)

| Worker | Subs/month | 6-month total |
|--------|-----------|--------------|
| worker1 (Cricket) | 2,500–4,000 | 15,000–24,000 |
| worker2 (Bhojpuri) | 1,200–2,100 | 7,200–12,600 |
| worker3 (Cursed) | 4,000–10,000 | 24,000–60,000 |

**Benchmark:** Khooni Monday (Hindi horror) reached 1M subscribers in year 1 spending ₹28,000 total.

---

## Architecture

```
Download pipeline
─────────────────────────────────────────────────────────────────
tiktok_search.py
  Fixed:  "virat kohli ipl"        (cricket)
  Fixed:  "dhoni cricket"          (cricket)
  Fixed:  "bhojpuri"               (bhojpuri)
  Fixed:  "bhojpuri song"          (bhojpuri)
  Fixed:  "haunted india ghost story"   (cursed)
  Fixed:  "india paranormal mystery"    (cursed)
       ↓ ~6 keywords × ~20 = ~120 candidates (metadata only)
       ↓ skip already-on-disk (by postId)
       ↓ sort by views globally → top 15 downloaded
       ↓ tagged with discoveredVia = keyword

DailymotionApiService
  Same 6 niche keywords via REST API
       ↓ dedup by postId → top 10 downloaded via yt-dlp
       ↓ tagged with discoveredVia

filterNicheMatchedCandidates()
       ↓ drops any video not matching any niche keyword cluster
       ↓ tagged "[fixed]" videos always pass through

SharedPool (~25 videos)
       ↓ pool sorted: tiktok → instagram → dailymotion, views desc
       ↓ if pool < 3 OR niche < 1, background download triggered
       ↓ auto-cleaned every run (files > 2 days deleted, metadata kept)

Upload pipeline (3 workers run in parallel)
─────────────────────────────────────────────────────────────────
Worker claims niche-matched video from pool
       ↓ isUploadedByAnyOtherWorker() — cross-worker dedup check
       ↓ EXCLUSIVE_PLATFORMS — skip if exclusive conflict exists
       ↓ VideoProcessor: random crop/flip/watermark → unique fingerprint
       ↓ MetadataHumanizer: per-worker Groq persona → title + desc + hashtags + pinnedComment
       ↓ title collision check → re-humanize with usedTitles injected if duplicate
       ↓ isGarbageTitle() validation on input and output
       ↓ upload to platform
       ↓ pool.release() after success → video available to other platforms/workers
       ↓ YouTube: set thumbnail + post pinned comment after upload
       └─ FB ↔ Instagram exclusive per worker (never both on same Meta account)

End-of-run trigger
       ↓ if totalOk == 0 after full worker run
       ↓ background thread fires Main.downloadViral() immediately
```

---

## Known Issues / Outstanding

| Issue | Status |
|-------|--------|
| Facebook upload can hang 90+ min blocking entire pipeline | No fix yet — need explicit HTTP timeout for FB resumable upload |
| Worker1 (Media Neutek) OAuth token may need re-authorization | Re-run `./run.sh` and complete browser flow |
| TikTok bot detection on "india cricket viral" keyword | Fixed: keyword replaced with "virat kohli ipl" + "dhoni cricket" |
| Percolator was never uploading | Fixed: pool.release() + end-of-run download trigger |

### Still to build

| Item | Impact |
|------|--------|
| Playlist auto-creation | Session time → homepage recommendations → 3–5x higher sub conversion |
| Facebook upload timeout | FB uploads can hang 90+ min blocking the pipeline |
| Feedback loop (keyword → subscriber tracking) | System gets smarter every week |

---

## Quick Start

```bash
mvn clean package
./run.sh             # download + upload
./run.sh download    # download only
./run.sh upload      # upload only
./run.sh dashboard   # web dashboard at http://localhost:9090
```

Dashboard runs permanently via LaunchAgent (`com.generator.dashboard.plist`) — auto-starts on login, auto-restarts on crash.

### Dashboard tabs

| Tab | What it shows |
|-----|---------------|
| Threads | Per-worker status, platform budget bars (green=ok, blue=full, red=fail, amber=overload), run controls |
| Uploads | All uploads grouped by date with thumbnails |
| Pool | All-time downloaded video history — on-disk videos normal, deleted videos greyed out; `discoveredVia` label shows which keyword found each video |
| History | Per-video cross-platform upload history with source platform icon |
| Failures | Failed uploads with thumbnail, worker display name, source icon, truncated error + expand; filterable by worker and platform |
| Platforms | Per-platform upload counts, 7-day sparkbar, worker breakdown, success rate |
| Live | Real platform data: top videos with thumbnails, views/likes/plays from YouTube/Facebook/Instagram APIs |
| Analytics | Inline SVG charts (cumulative views + views by date); best hour/day to post, view velocity, engagement rate, tag performance, genre breakdown, weekly trend |

---

## Platform Status

### YouTube — ACTIVE
- 3 workers, each with separate Google Cloud project (independent 10K units/day quota)
- worker1: Media Neutek — niche: cricket — country: India — keywords: cricket, IPL, virat kohli, dhoni...
- worker2: Lazy Ninja — niche: bhojpuri — language: Hindi (`setDefaultLanguage("hi")`)
- worker3: Percolator — niche: cursed/haunted India
- 1 Short + 1 Video per worker per day (reduced from 5+2 to prevent algorithm confusion on new channels)
- All workers: `setMadeForKids(false)` — MFK kills recommendations and comments
- **Monetization**: YouTube Partner Program (YPP) — ad revenue share
- **Minimum to monetize**: 1,000 subscribers + 4,000 watch hours OR 10M Shorts views (90 days)
- **CPM range**: $0.50–$4 (Shorts), $2–$8 (regular)
- **Earnings**: $125–1,000/month at scale

### Facebook — ACTIVE
- Uploads Reels and regular videos to Facebook Pages
- Instagram-sourced videos blocked (Content ID risk on Meta cross-posting)
- Uses Graph API v21.0
- **Monetization**: In-stream ads + Reels Play bonus
- **Minimum to monetize (In-stream ads)**: 10,000 page followers + 600,000 total minutes viewed in last 60 days
- **Earnings**: $45–300/month at scale

### Dailymotion — ACTIVE
- Simple REST API, no complex OAuth
- 5 videos/day per worker × 3 workers = 15 total (watch ~12–15/day rate limit across accounts)
- **Monetization**: Dailymotion Partner Program — ad revenue share
- **Earnings**: $50–150/month at scale

### Instagram — ACTIVE (worker2 only)
- Uses local HTTP server + cloudflared tunnel on port 8090
- Uses Facebook Page access token (NOT a separate Instagram token)
- worker2 (Lazy Ninja): userId `17841412838320363`
- Instagram-sourced videos blocked from instagram-reel platform (Content ID risk)
- **Earnings**: $40–200/month at scale — low priority until account size grows

### TikTok — PENDING REVIEW
- App submitted for review multiple times; awaiting approval
- **Monetization**: Creator Rewards Program (10K followers + 100K views/30d)
- **Earnings**: $200–800/month at scale

### Snapchat — BUILT, INACTIVE
- Service class exists (`SnapchatUploadService.java`), not wired into workers
- Low priority, activate after TikTok/Instagram sorted

### Rumble — BUILT, INACTIVE
- Service class exists (`RumbleUploadService.java`)
- No follower minimum — easiest to monetize; activate anytime
- **Earnings**: $25–100/month

### OK.ru — BUILT, INACTIVE
- Russia/CIS market; complex payment rails post-2022

---

## Platforms Investigated & Rejected

| Platform | Reason |
|----------|--------|
| **Bilibili** | Requires Chinese national ID — blocked for foreign creators |
| **TikTok/Douyin (China)** | Strictly original content only; requires Chinese ID |
| **WeChat / Weibo** | Chinese platforms, require Chinese ID and bank |
| **Kwai (Kuaishou)** | Creator monetization not available in Europe; no public upload API |
| **Twitter/X** | Requires 5M impressions/month for revenue share; not worth it until scale |
| **Josh / Moj / ShareChat** | Indian platforms; small payout, limited international payment support |
| **Reddit** | Persistent 429 rate limiting on all subreddits |
| **Bluesky** | Western content; Indian content sparse |
| **Mastodon** | No monetization |

---

## Earnings Projection (3 channels, all platforms active, month 10)

| Platform | CPM Range | Monthly @ M6 | Monthly @ M10 |
|----------|-----------|--------------|---------------|
| YouTube | $0.50–$8 | $30–200 | $125–1,000 |
| Facebook | $0.50–$5 | $10–80 | $45–300 |
| Instagram | $0–$2 | $0–20 | $40–200 |
| Dailymotion | $0.50–$2 | $15–60 | $50–150 |
| TikTok (if approved) | $0.40–$1 | $0 | $200–800 |
| **Total (active)** | | **$55–360** | **$260–1,750** |

**Realistic landing zone: $1,200–1,800/month by month 10** (3 workers, all active platforms).

---

## Local credentials

Copy `secrets.properties.example` to `secrets.properties` and `workers.example.json` to `workers.json` in the project root. Fill in the services you use. Environment variables with the same names override properties. Keep both local files private and rotate any credentials previously committed.

## Workers Config (`workers.json`)

```json
{
  "workers": [
    {
      "id": "worker1",
      "name": "Media Neutek",
      "niche": "cricket",
      "youtube": { "tokenDir": "./tokens/worker1", "secretsFile": "./client_secrets.json" },
      "facebook": { "pageId": "...", "userToken": "..." },
      "dailymotion": { "apiKey": "...", "apiSecret": "...", "tokenFile": "./tokens/worker1/dm_token.json" }
    },
    {
      "id": "worker2",
      "name": "Lazy Ninja",
      "niche": "bhojpuri",
      "youtube": { "tokenDir": "./tokens/worker2", "secretsFile": "./tokens/worker2/client_secrets.json" },
      "instagram": { "userId": "17841412838320363", "accessToken": "..." },
      "facebook": { "pageId": "...", "userToken": "..." },
      "dailymotion": { "apiKey": "...", "apiSecret": "...", "tokenFile": "./tokens/worker2/dm_token.json" }
    },
    {
      "id": "worker3",
      "name": "Percolator",
      "niche": "cursed",
      "youtube": { "tokenDir": "./tokens/worker3", "secretsFile": "./tokens/worker3/client_secrets.json" },
      "facebook": { "pageId": "...", "userToken": "..." },
      "dailymotion": { "apiKey": "...", "apiSecret": "...", "tokenFile": "./tokens/worker3/dm_token.json" }
    }
  ]
}
```

---

## Setup Required

1. `client_secrets.json` — Google OAuth for worker1 YouTube (in project root)
2. `tokens/worker2/client_secrets.json` — separate Google Cloud project for worker2
3. `tokens/worker3/client_secrets.json` — separate Google Cloud project for worker3
4. `tokens/` — YouTube OAuth tokens (auto-generated on first run per worker via browser flow)
5. `AppConfig.java` — API keys: Groq, Pexels
6. `workers.json` — per-worker credentials: Facebook pageId/token, Instagram userId, Dailymotion keys
7. `pip3 install TikTokApi && python3 -m playwright install chromium` — Python TikTok scraper deps

---

## Project Structure

```
src/
  main/java/com/generator/
    DashboardMain.java         Web dashboard entry point (permanent LaunchAgent)
    OrchestratorMain.java      Upload pipeline entry point
    AccountWorker.java         Per-worker upload logic
    Main.java                  Core download + upload pipeline
    DownloadMain.java          Download-only entry point
    SharedPool.java            Thread-safe video pool with niche-aware counting
    WorkerScheduler.java       Staggered multi-worker scheduler
    config/
      AppConfig.java           Niche keywords, platform limits
      WorkerConfig.java        Per-worker config model
    download/
      TikTokApiService.java    Calls tiktok_search.py, parses JSON, builds VideoPost list
      DailymotionApiService.java  Dailymotion REST API download
      MediaDownloadService.java   yt-dlp wrapper + local thumbnail downloader
    upload/
      YouTubeUploadService.java
      FacebookUploadService.java
      InstagramUploadService.java
      DailymotionUploadService.java
      TiktokUploadService.java
      SnapchatUploadService.java
      RumbleUploadService.java
      OkRuUploadService.java
    service/
      MetadataHumanizerService.java   Groq AI metadata rewrite (per-worker niche persona)
      VideoProcessor.java             FFmpeg mutation (crop/flip/watermark) — unique fingerprint per upload
tiktok_search.py        TikTok keyword search (TikTokApi + Playwright)
run.sh                  Pipeline runner (download + upload + dashboard modes)
workers.json            Multi-worker configuration
media/
  viral-reels/          Downloaded video pool (auto-cleaned after 2 days)
  upload_log.json       Upload history (worker1)
  upload_log_worker2.json
  upload_log_worker3.json
  dashboard.log         DashboardMain stdout/stderr
tokens/                 OAuth tokens per worker
~/Library/LaunchAgents/
  com.generator.dashboard.plist   Permanent DashboardMain LaunchAgent
```

---

## Related Projects

- **`generator-browser/`** — Selenium-based uploader for platforms with no API (Bilibili). Uses persistent Chrome profile.
- **`media-neutek-legal/`** — Landing page for TikTok/Facebook app review (ShortsAI branding)
- **`shorts-ui/`** — Spring Boot demo app (port 8081) for YouTube API compliance screencast
